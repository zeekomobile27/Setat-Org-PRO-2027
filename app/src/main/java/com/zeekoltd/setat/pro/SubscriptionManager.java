package com.zeekoltd.setat.pro;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.revenuecat.purchases.CustomerInfo;
import com.revenuecat.purchases.Offering;
import com.revenuecat.purchases.Offerings;
import com.revenuecat.purchases.Package;
import com.revenuecat.purchases.Purchases;
import com.revenuecat.purchases.PurchasesConfiguration;
import com.revenuecat.purchases.PurchasesError;
import com.revenuecat.purchases.interfaces.PurchaseCallback;
import com.revenuecat.purchases.interfaces.ReceiveCustomerInfoCallback;
import com.revenuecat.purchases.interfaces.ReceiveOfferingsCallback;
import com.revenuecat.purchases.interfaces.UpdatedCustomerInfoListener;
import com.revenuecat.purchases.models.EntitlementInfo;
import com.revenuecat.purchases.models.EntitlementVerificationMode;
import com.revenuecat.purchases.models.VerificationResult;
import com.revenuecat.purchases.models.StoreTransaction;

import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;

/** Single owner of RevenueCat state. Subscription access is never persisted locally. */
public final class SubscriptionManager {
    public static final String ENTITLEMENT_ID = "pro";
    public static final String PUBLIC_API_KEY = "goog_FHWiQPercyhXnouBbqcKGlRUtOF";
    private static final long STATUS_TIMEOUT_MS = 1800L;
    private static final SubscriptionManager INSTANCE = new SubscriptionManager();

    public interface StatusListener { void onStatusChanged(boolean active); }
    @FunctionalInterface
    public interface OfferingListener {
        void onOfferingLoaded(@Nullable Offering offering, @Nullable Package monthlyPackage);
    }
    public interface PurchaseResultListener {
        void onSuccess(boolean active);
        void onError(@NonNull PurchasesError error, boolean userCancelled);
        default void onUnavailable() { }
    }
    public interface RestoreResultListener {
        void onSuccess(boolean active);
        void onError(@NonNull PurchasesError error);
        default void onUnavailable() { }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArraySet<StatusListener> listeners = new CopyOnWriteArraySet<>();
    private volatile boolean initialized;
    private volatile boolean proActive;
    private volatile boolean statusResolved;
    private volatile CustomerInfo latestCustomerInfo;
    private volatile Context appContext;

    private final UpdatedCustomerInfoListener updatedCustomerInfoListener = this::acceptCustomerInfo;

    private SubscriptionManager() { }
    public static SubscriptionManager getInstance() { return INSTANCE; }

    public synchronized void initialize(@NonNull Context context) {
        appContext = context.getApplicationContext();
        if (initialized) return;
        try {
            PurchasesConfiguration configuration = new PurchasesConfiguration.Builder(appContext, PUBLIC_API_KEY)
                    .entitlementVerificationMode(EntitlementVerificationMode.ENFORCED)
                    .build();
            Purchases.configure(configuration);
            Purchases.getSharedInstance().setUpdatedCustomerInfoListener(updatedCustomerInfoListener);
            initialized = true;
            // No locally cached boolean is trusted. Query RevenueCat and leave the initial state locked
            // until an authenticated, verified CustomerInfo response arrives.
            checkSubscriptionStatus(active -> { });
        } catch (RuntimeException error) {
            initialized = false; // A later call retries configuration.
            android.util.Log.e("SubscriptionManager", "RevenueCat initialization failed", error);
        }
    }

    public boolean isProActive() { return proActive; }
    public boolean isStatusResolved() { return statusResolved; }

    public void addStatusListener(@NonNull StatusListener listener) {
        listeners.add(listener);
        mainHandler.post(() -> listener.onStatusChanged(proActive));
    }

    public void removeStatusListener(@NonNull StatusListener listener) { listeners.remove(listener); }

    private boolean hasVerifiedPro(@Nullable CustomerInfo info) {
        if (info == null) return false;
        EntitlementInfo entitlement = info.getEntitlements().get(ENTITLEMENT_ID);
        VerificationResult verification = entitlement == null ? null : entitlement.getVerification();
        return entitlement != null && entitlement.isActive()
                && (verification == VerificationResult.VERIFIED
                    || verification == VerificationResult.VERIFIED_ON_DEVICE);
    }

    private void acceptCustomerInfo(@NonNull CustomerInfo info) {
        latestCustomerInfo = info;
        statusResolved = true;
        boolean active = hasVerifiedPro(info);
        boolean changed = proActive != active;
        proActive = active;
        mainHandler.post(() -> {
            for (StatusListener listener : listeners) listener.onStatusChanged(active);
            if (active) YandexAdsHelper.destroyInstance();
        });
    }

    /** Returns promptly with the confirmed in-memory state after a short timeout; refreshes asynchronously. */
    public void checkSubscriptionStatus(@NonNull java.util.function.Consumer<Boolean> callback) {
        ensureInitialized();
        AtomicBoolean delivered = new AtomicBoolean(false);
        Runnable timeout = () -> {
            if (delivered.compareAndSet(false, true)) callback.accept(proActive);
        };
        mainHandler.postDelayed(timeout, STATUS_TIMEOUT_MS);
        if (!initialized) {
            mainHandler.post(() -> { if (delivered.compareAndSet(false, true)) callback.accept(proActive); });
            return;
        }
        try {
            Purchases.getSharedInstance().getCustomerInfo(new ReceiveCustomerInfoCallback() {
                @Override public void onReceived(@NonNull CustomerInfo customerInfo) {
                    acceptCustomerInfo(customerInfo);
                    if (delivered.compareAndSet(false, true)) {
                        mainHandler.removeCallbacks(timeout);
                        callback.accept(proActive);
                    }
                }
                @Override public void onError(@NonNull PurchasesError error) {
                    if (delivered.compareAndSet(false, true)) {
                        mainHandler.removeCallbacks(timeout);
                        callback.accept(proActive);
                    }
                }
            });
        } catch (RuntimeException error) {
            if (delivered.compareAndSet(false, true)) {
                mainHandler.removeCallbacks(timeout);
                callback.accept(proActive);
            }
        }
    }

    private void ensureInitialized() {
        Context context = appContext;
        if (!initialized && context != null) initialize(context);
    }

    public void fetchCurrentOffering(@NonNull OfferingListener callback) {
        ensureInitialized();
        if (!initialized) {
            callback.onOfferingLoaded(null, null);
            return;
        }
        Purchases.getSharedInstance().getOfferings(new ReceiveOfferingsCallback() {
            @Override public void onReceived(@NonNull Offerings offerings) {
                Offering offering = offerings.getCurrent();
                Package monthly = null;
                if (offering != null) {
                    for (Package candidate : offering.getAvailablePackages()) {
                        if (candidate.getPackageType() == com.revenuecat.purchases.PackageType.MONTHLY) {
                            monthly = candidate;
                            break;
                        }
                        // Custom package IDs do not encode a billing period. Accept one only
                        // when its actual store product confirms a one-month renewal period.
                        if (candidate.getPackageType() == com.revenuecat.purchases.PackageType.CUSTOM
                                && candidate.getProduct().getPeriod() != null
                                && "P1M".equals(candidate.getProduct().getPeriod().getIso8601())) {
                            monthly = candidate;
                            break;
                        }
                    }
                    // Some RevenueCat dashboards expose a single monthly product as a
                    // custom package. In that case, use the sole available package only
                    // after its store product confirms a one-month billing period.
                    if (monthly == null && offering.getAvailablePackages().size() == 1) {
                        Package onlyPackage = offering.getAvailablePackages().get(0);
                        if (onlyPackage.getProduct().getPeriod() != null
                                && "P1M".equals(onlyPackage.getProduct().getPeriod().getIso8601())) {
                            monthly = onlyPackage;
                        }
                    }
                }
                callback.onOfferingLoaded(offering, monthly);
            }
            @Override public void onError(@NonNull PurchasesError error) { callback.onOfferingLoaded(null, null); }
        });
    }

    public void purchaseMonthlyPackage(@NonNull Activity activity, @NonNull Package pkg,
                                       @NonNull PurchaseResultListener callback) {
        ensureInitialized();
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (!initialized) { callback.onUnavailable(); return; }
        Purchases.getSharedInstance().purchasePackage(activity, pkg, new PurchaseCallback() {
            @Override public void onCompleted(@Nullable StoreTransaction transaction, @NonNull CustomerInfo customerInfo) {
                acceptCustomerInfo(customerInfo);
                callback.onSuccess(hasVerifiedPro(customerInfo));
            }
            @Override public void onError(@NonNull PurchasesError error, boolean userCancelled) {
                callback.onError(error, userCancelled);
            }
        });
    }

    public void restorePurchases(@NonNull RestoreResultListener callback) {
        ensureInitialized();
        if (!initialized) { callback.onUnavailable(); return; }
        Purchases.getSharedInstance().restorePurchases(new ReceiveCustomerInfoCallback() {
            @Override public void onReceived(@NonNull CustomerInfo customerInfo) {
                acceptCustomerInfo(customerInfo);
                callback.onSuccess(hasVerifiedPro(customerInfo));
            }
            @Override public void onError(@NonNull PurchasesError error) { callback.onError(error); }
        });
    }
}
