package com.zeekoltd.setat.pro;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ScrollView;
import android.widget.ImageView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.WeakHashMap;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;

import com.revenuecat.purchases.Package;
import com.revenuecat.purchases.PurchasesError;
import com.revenuecat.purchases.PurchasesErrorCode;

public final class SubscriptionDialogHelper {
    private static final String PLAY_SUBSCRIPTIONS_URL = "https://play.google.com/store/account/subscriptions";
    private static final Map<Dialog, DeferredPurchase> deferredPurchases = new WeakHashMap<>();
    private SubscriptionDialogHelper() { }

    private static final class DeferredPurchase {
        final WeakReference<Activity> activity;
        final WeakReference<Dialog> dialog;
        final WeakReference<TextView> selected;
        final WeakReference<TextView> other;
        final WeakReference<ProgressBar> progress;
        final Package pkg;
        final AgeDeferredActionGate gate = new AgeDeferredActionGate();
        final boolean english;
        final boolean changingPlan;
        final Runnable stateListener;
        final Application application;
        final Application.ActivityLifecycleCallbacks lifecycleCallbacks;
        boolean dispatchPosted;

        DeferredPurchase(Activity activity, Dialog dialog, Package pkg, boolean english,
                         boolean changingPlan, TextView selected, TextView other, ProgressBar progress) {
            this.activity = new WeakReference<>(activity);
            this.dialog = new WeakReference<>(dialog);
            this.pkg = pkg;
            this.english = english;
            this.changingPlan = changingPlan;
            this.application = activity.getApplication();
            this.selected = new WeakReference<>(selected);
            this.other = new WeakReference<>(other);
            this.progress = new WeakReference<>(progress);
            this.stateListener = this::onAgeStateChanged;
            this.lifecycleCallbacks = new Application.ActivityLifecycleCallbacks() {
                @Override public void onActivityCreated(Activity a, android.os.Bundle state) { }
                @Override public void onActivityStarted(Activity a) { }
                @Override public void onActivityResumed(Activity a) {
                    if (a == DeferredPurchase.this.activity.get()) continueIfEligible();
                }
                @Override public void onActivityPaused(Activity a) { }
                @Override public void onActivityStopped(Activity a) { }
                @Override public void onActivitySaveInstanceState(Activity a, android.os.Bundle state) { }
                @Override public void onActivityDestroyed(Activity a) {
                    if (a == DeferredPurchase.this.activity.get()) cancel();
                }
            };
            application.registerActivityLifecycleCallbacks(lifecycleCallbacks);
        }

        void onAgeStateChanged() {
            Activity owner = activity.get();
            Dialog planDialog = dialog.get();
            AgeProtectionManager.State age = AgeProtectionManager.getState();
            if (owner == null || planDialog == null || !planDialog.isShowing()
                    || owner.isFinishing() || owner.isDestroyed()
                    || age == AgeProtectionManager.State.TEEN || age == AgeProtectionManager.State.MINOR
                    || age == AgeProtectionManager.State.AGE_NOT_SHARED
                    || age == AgeProtectionManager.State.APPROVAL_RESTRICTED
                    || age == AgeProtectionManager.State.LOCAL_SCREEN_CANCELLED) {
                cancel();
                return;
            }
            if (AgeProtectionManager.allowsPurchaseRequests()) continueIfEligible();
        }

        void continueIfEligible() {
            Activity owner = activity.get();
            Dialog planDialog = dialog.get();
            if (owner == null || planDialog == null || !planDialog.isShowing()
                    || owner.isFinishing() || owner.isDestroyed()
                    || !AgeProtectionManager.allowsPurchaseRequests() || dispatchPosted) return;
            dispatchPosted = true;
            // Defer until the age dialog's click/dismiss stack has unwound.
            owner.getWindow().getDecorView().post(() -> {
                dispatchPosted = false;
                TextView selectedText = selected.get();
                TextView otherText = other.get();
                ProgressBar selectedProgress = progress.get();
                if (selectedText == null || otherText == null || selectedProgress == null
                        || !planDialog.isShowing()) { cancel(); return; }
                boolean hostValid = !owner.isFinishing() && !owner.isDestroyed()
                        && owner.getWindow() != null
                        && owner.getWindow().getDecorView().isAttachedToWindow();
                boolean hostResumed = owner instanceof LifecycleOwner
                        && ((LifecycleOwner) owner).getLifecycle().getCurrentState()
                        .isAtLeast(Lifecycle.State.RESUMED);
                if (!gate.tryClaim(AgeProtectionManager.allowsPurchaseRequests(), hostValid, hostResumed)) return;
                detach();
                // The original plan tap is held; Google Play still presents its
                // own purchase confirmation. No purchase is submitted on app launch.
                beginPurchase(owner, planDialog, english, changingPlan, pkg,
                        selectedText, otherText, selectedProgress);
            });
        }

        void cancel() {
            gate.cancel();
            detach();
        }

        void detach() {
            AgeProtectionManager.removeListener(stateListener);
            try { application.unregisterActivityLifecycleCallbacks(lifecycleCallbacks); }
            catch (IllegalArgumentException ignored) { }
            Dialog planDialog = dialog.get();
            if (planDialog != null) synchronized (deferredPurchases) { deferredPurchases.remove(planDialog); }
        }
    }

    public static void show(@NonNull Activity activity, @NonNull String lang) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (SubscriptionManager.getInstance().isProActive()) {
            showActiveMembership(activity, lang);
            return;
        }
        showPlanOptions(activity, lang, false);
    }

    private static void showPlanOptions(@NonNull Activity activity, @NonNull String lang,
                                       boolean changingPlan) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        final boolean en = "en".equals(lang);
        View root = LayoutInflater.from(activity).inflate(R.layout.dialog_base_glass, null, false);
        LinearLayout content = makeScrollableContent(activity, root);
        Dialog dialog = createDialog(activity, root, lang);
        MovingBorderView border = root.findViewById(R.id.centerMovingBorder);
        if (border != null) { border.setCornerRadius(14f); border.setGlowColor("#FFD700"); border.setContinuousMode(true); }

        TextView title = root.findViewById(R.id.tvDialogTitle);
        TextView description = root.findViewById(R.id.tvDialogDescription);
        title.setVisibility(View.VISIBLE);
        title.setText(changingPlan
                ? (en ? "Change VIP plan 👑" : "تغيير خطة VIP 👑")
                : (en ? "Upgrade to VIP 👑" : "ارتقِ بتجربتك إلى VIP 👑"));
        title.setTextColor(Color.parseColor("#FFD700"));
        title.setTextSize(17f);
        setMarketingBullets(activity, content, description, en);
        ImageView icon = new ImageView(activity);
        icon.setImageResource(R.drawable.ic_remove_ads);
        icon.setColorFilter(Color.parseColor("#FFD700"));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(activity, 34), dp(activity, 34));
        iconParams.gravity = Gravity.CENTER;
        iconParams.bottomMargin = dp(activity, 6);
        content.addView(icon, 0, iconParams);
        LinearLayout buttons = root.findViewById(R.id.dialogDynamicContainer);
        buttons.setVisibility(View.VISIBLE);
        LinearLayout purchaseRow = new LinearLayout(activity);
        purchaseRow.setOrientation(LinearLayout.HORIZONTAL);
        purchaseRow.setGravity(Gravity.CENTER);
        purchaseRow.setWeightSum(2f);
        LinearLayout.LayoutParams purchaseRowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        purchaseRowParams.bottomMargin = dp(activity, 2);
        buttons.addView(purchaseRow, purchaseRowParams);
        TextView weeklyText = addCardButton(activity, purchaseRow,
                en ? "Weekly\nLoading price…" : "أسبوعي\nجاري تحميل السعر…", "#00FFFF", true);
        TextView monthlyText = addCardButton(activity, purchaseRow,
                en ? "Monthly\nLoading price…" : "شهري\nجاري تحميل السعر…", "#FFD700", true);
        ProgressBar weeklyProgress = addProgressIndicator(activity, weeklyText);
        ProgressBar monthlyProgress = addProgressIndicator(activity, monthlyText);
        weeklyText.setEnabled(false);
        monthlyText.setEnabled(false);

        final Package[] weeklySelected = {null};
        final Package[] monthlySelected = {null};
        weeklyText.setOnClickListener(v -> beginPurchase(activity, dialog, en, changingPlan,
                weeklySelected[0], weeklyText, monthlyText, weeklyProgress));
        monthlyText.setOnClickListener(v -> beginPurchase(activity, dialog, en, changingPlan,
                monthlySelected[0], monthlyText, weeklyText, monthlyProgress));

        TextView restoreText = addButton(activity, buttons,
                en ? "Restore purchases" : "استعادة المشتريات", "#00FFFF", null);
        restoreText.setOnClickListener(v -> {
            restoreText.setEnabled(false);
            SubscriptionManager.getInstance().restorePurchases(new SubscriptionManager.RestoreResultListener() {
                @Override public void onSuccess(boolean active) {
                    restoreText.setEnabled(true);
                    if (active) { AdFreePromoManager.markPurchased(activity); dialog.dismiss(); showPurchaseSuccess(activity, en); }
                    else Toast.makeText(activity, en ? "No active purchases were found." : "لم يتم العثور على مشتريات فعالة.", Toast.LENGTH_LONG).show();
                }
                @Override public void onError(@NonNull PurchasesError error) {
                    restoreText.setEnabled(true);
                    Toast.makeText(activity, en ? "Could not restore purchases. Please try again." : "تعذرت استعادة المشتريات. حاول مرة أخرى.", Toast.LENGTH_LONG).show();
                }
                @Override public void onUnavailable() {
                    restoreText.setEnabled(true);
                    Toast.makeText(activity, en ? "Purchases are temporarily unavailable. Please try again." : "الشراء غير متاح مؤقتاً. يرجى المحاولة لاحقاً.", Toast.LENGTH_LONG).show();
                }
            });
        });
        TextView close = addButton(activity, buttons, en ? "Close" : "إغلاق", "#A0A0A0", null);
        close.setOnClickListener(v -> {
            if (!changingPlan) AdFreePromoManager.markLater(activity);
            dialog.dismiss();
        });
        TextView compliance = new TextView(activity);
        compliance.setText(en ? "Auto-renews via Google Play. Cancel anytime."
                : "يتجدد تلقائياً عبر Google Play. ألغِه بأي وقت.");
        compliance.setTextColor(Color.parseColor("#B3FFFFFF"));
        compliance.setTextSize(10);
        compliance.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams complianceParams = new LinearLayout.LayoutParams(-1, -2);
        complianceParams.topMargin = dp(activity, 4);
        buttons.addView(compliance, complianceParams);
        dialog.show();

        SubscriptionManager.getInstance().fetchCurrentOffering((offering, weekly, monthly) -> {
            if (!dialog.isShowing() || activity.isFinishing()) return;
            weeklySelected[0] = weekly;
            monthlySelected[0] = monthly;
            String activeProductId = changingPlan
                    ? SubscriptionManager.getInstance().getActivePlanStoreProductIdentifier() : null;
            if (changingPlan && activeProductId == null) {
                String unavailable = en ? "Current plan unavailable\nRestore purchases first"
                        : "تعذر تحديد خطتك الحالية\nاستعد المشتريات أولاً";
                weeklyText.setText(unavailable);
                monthlyText.setText(unavailable);
                weeklyText.setEnabled(false);
                monthlyText.setEnabled(false);
                return;
            }
            setPlanCard(weeklyText, weekly, activeProductId, changingPlan, en, true);
            setPlanCard(monthlyText, monthly, activeProductId, changingPlan, en, false);
        });
    }

    private static ProgressBar addProgressIndicator(Activity activity, TextView text) {
        ProgressBar progress = new ProgressBar(activity);
        progress.setIndeterminate(true);
        progress.setVisibility(View.GONE);
        if (text.getParent() instanceof FrameLayout) {
            FrameLayout buttonContent = (FrameLayout) text.getParent();
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    dp(activity, 18), dp(activity, 18), Gravity.END | Gravity.CENTER_VERTICAL);
            params.rightMargin = dp(activity, 14);
            buttonContent.addView(progress, params);
        }
        return progress;
    }

    private static void setPlanCard(TextView text, @Nullable Package pkg,
                                    @Nullable String activeProductId, boolean changingPlan,
                                    boolean en, boolean weekly) {
        if (pkg == null) {
            text.setText(en ? "Plan unavailable\nTry again later" : "الخطة غير متاحة\nحاول لاحقاً");
            text.setEnabled(false);
            return;
        }
        String price = pkg.getProduct().getPrice().getFormatted();
        String period = en ? (weekly ? " / week" : " / month") : (weekly ? " / أسبوع" : " / شهر");
        boolean isCurrent = changingPlan && activeProductId != null
                && activeProductId.equals(pkg.getProduct().getId());
        String label;
        if (isCurrent) {
            label = en ? "Current plan\n" + price + period : "الخطة الحالية\n" + price + period;
            text.setEnabled(false);
        } else if (changingPlan) {
            label = en ? "Change plan\n" + price + period : "تغيير الخطة\n" + price + period;
            text.setEnabled(true);
        } else {
            label = en ? (weekly ? "Weekly\n" : "Monthly\n") + price + period
                    : (weekly ? "أسبوعي\n" : "شهري\n") + price + period;
            text.setEnabled(true);
        }
        text.setText(label);
    }

    private static void beginPurchase(Activity activity, Dialog dialog, boolean en,
                                      boolean changingPlan, @Nullable Package pkg,
                                      TextView selectedText, TextView otherText,
                                      ProgressBar selectedProgress) {
        if (!AgeProtectionManager.allowsPurchaseRequests()) {
            AgeProtectionManager.State age = AgeProtectionManager.getState();
            if (AgeDeferredActionGate.canWaitForPurchase(age)) {
                deferPurchase(activity, dialog, en, changingPlan, pkg, selectedText, otherText, selectedProgress);
            }
            AgeProtectionManager.showRestriction(activity);
            return;
        }
        if (pkg == null || activity.isFinishing() || activity.isDestroyed()) {
            Toast.makeText(activity, en ? "Plan is temporarily unavailable. Please try again."
                    : "الخطة غير متاحة مؤقتاً. حاول مرة أخرى.", Toast.LENGTH_LONG).show();
            return;
        }
        boolean selectedWasEnabled = selectedText.isEnabled();
        boolean otherWasEnabled = otherText.isEnabled();
        selectedText.setEnabled(false);
        otherText.setEnabled(false);
        selectedProgress.setVisibility(View.VISIBLE);
        SubscriptionManager.getInstance().purchaseSubscriptionPackage(activity, pkg,
                new SubscriptionManager.PurchaseResultListener() {
            private void resetButtons() {
                selectedProgress.setVisibility(View.GONE);
                if (dialog.isShowing()) {
                    selectedText.setEnabled(selectedWasEnabled);
                    otherText.setEnabled(otherWasEnabled);
                }
            }
            @Override public void onSuccess(boolean active) {
                resetButtons();
                if (!active) {
                    Toast.makeText(activity, en ? "Purchase is being verified. Please check again shortly."
                            : "يجري التحقق من الشراء. يرجى المحاولة بعد قليل.", Toast.LENGTH_LONG).show();
                    return;
                }
                dialog.dismiss();
                AdFreePromoManager.markPurchased(activity);
                showPurchaseSuccess(activity, en, changingPlan);
            }
            @Override public void onError(@NonNull PurchasesError error, boolean userCancelled) {
                resetButtons();
                if (userCancelled) return;
                if (error.getCode() == PurchasesErrorCode.PaymentPendingError) {
                    Toast.makeText(activity, en ? "Payment or approval is pending. Access will be enabled after Google Play confirms the purchase."
                            : "عملية الدفع أو الموافقة قيد الانتظار. سيتم تفعيل العضوية بعد تأكيد الشراء من Google Play.", Toast.LENGTH_LONG).show();
                    return;
                }
                Toast.makeText(activity, en ? "Purchase could not be completed. Please try again."
                        : "تعذر إكمال الشراء. حاول مرة أخرى.", Toast.LENGTH_LONG).show();
            }
            @Override public void onUnavailable() {
                resetButtons();
                Toast.makeText(activity, en ? "Purchases are temporarily unavailable. Please try again."
                        : "الشراء غير متاح مؤقتاً. حاول مرة أخرى.", Toast.LENGTH_LONG).show();
            }
        });
    }

    private static void deferPurchase(Activity activity, Dialog dialog, boolean en,
                                      boolean changingPlan, @Nullable Package pkg,
                                      TextView selectedText, TextView otherText,
                                      ProgressBar selectedProgress) {
        if (pkg == null || activity.isFinishing() || activity.isDestroyed() || !dialog.isShowing()) return;
        synchronized (deferredPurchases) {
            if (deferredPurchases.containsKey(dialog)) return;
            DeferredPurchase deferred = new DeferredPurchase(activity, dialog, pkg, en,
                    changingPlan, selectedText, otherText, selectedProgress);
            deferredPurchases.put(dialog, deferred);
            AgeProtectionManager.addListener(deferred.stateListener);
            dialog.setOnDismissListener(ignored -> deferred.cancel());
        }
    }

    public static void showActiveMembership(@NonNull Activity activity, @NonNull String lang) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        boolean en = "en".equals(lang);
        View root = LayoutInflater.from(activity).inflate(R.layout.dialog_base_glass, null, false);
        makeScrollableContent(activity, root);
        Dialog dialog = createDialog(activity, root, lang);
        MovingBorderView border = root.findViewById(R.id.centerMovingBorder);
        if (border != null) { border.setCornerRadius(14f); border.setGlowColor("#FFD700"); border.setContinuousMode(true); }
        LinearLayout content = findScrollableContent(root);
        ImageView icon = new ImageView(activity);
        icon.setImageResource(R.drawable.ic_remove_ads);
        icon.setColorFilter(Color.parseColor("#FFD700"));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(activity, 34), dp(activity, 34));
        iconParams.gravity = Gravity.CENTER;
        iconParams.bottomMargin = dp(activity, 6);
        content.addView(icon, 0, iconParams);
        TextView title = root.findViewById(R.id.tvDialogTitle);
        title.setVisibility(View.VISIBLE); title.setText(en ? "VIP Active 👑" : "عضوية VIP مفعّلة 👑"); title.setTextColor(Color.parseColor("#FFD700"));
        TextView desc = root.findViewById(R.id.tvDialogDescription);
        desc.setVisibility(View.VISIBLE); desc.setText(en ? "Thank you for supporting the app. Your experience is ad-free." : "شكراً لدعمك للتطبيق. استمتع بتجربة خالية من الإعلانات.");
        LinearLayout buttons = root.findViewById(R.id.dialogDynamicContainer);
        TextView changePlan = addButton(activity, buttons,
                en ? "Change subscription plan" : "تغيير خطة الاشتراك", "#00FFFF", null);
        changePlan.setOnClickListener(v -> {
            dialog.dismiss();
            showPlanOptions(activity, lang, true);
        });
        TextView manage = addButton(activity, buttons, en ? "Manage subscription in Google Play" : "إدارة الاشتراك في Google Play", "#FFD700", null);
        manage.setTextSize(14);
        manage.setOnClickListener(v -> {
            try { activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(PLAY_SUBSCRIPTIONS_URL))); }
            catch (Exception ignored) { }
        });
        TextView close = addButton(activity, buttons, en ? "Close" : "إغلاق", "#A0A0A0", null);
        close.setOnClickListener(v -> dialog.dismiss());
        dialog.show();
    }

    private static void showPurchaseSuccess(Activity activity, boolean en) {
        showPurchaseSuccess(activity, en, false);
    }

    private static void showPurchaseSuccess(Activity activity, boolean en, boolean changingPlan) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        View root = LayoutInflater.from(activity).inflate(R.layout.dialog_base_glass, null, false);
        makeScrollableContent(activity, root);
        Dialog dialog = createDialog(activity, root, en ? "en" : "ar");
        MovingBorderView border = root.findViewById(R.id.centerMovingBorder);
        if (border != null) { border.setCornerRadius(14f); border.setGlowColor("#FFD700"); border.setContinuousMode(true); }
        TextView title = root.findViewById(R.id.tvDialogTitle);
        title.setVisibility(View.VISIBLE);
        title.setText(changingPlan
                ? (en ? "Plan change confirmed 👑" : "تم تأكيد تغيير الخطة 👑")
                : (en ? "VIP Activated! 👑" : "تم تفعيل عضوية VIP بنجاح! 👑"));
        title.setTextColor(Color.parseColor("#FFD700"));
        TextView description = root.findViewById(R.id.tvDialogDescription);
        description.setVisibility(View.VISIBLE);
        description.setText(changingPlan
                ? (en ? "Google Play will apply the change according to your subscription settings."
                        : "سيطبّق Google Play التغيير وفق إعدادات اشتراكك.")
                : (en ? "Enjoy an ad-free experience. Thank you for your support!"
                        : "استمتع بالتطبيق بدون إعلانات. شكراً لدعمك!"));
        LinearLayout buttons = root.findViewById(R.id.dialogDynamicContainer);
        TextView close = addButton(activity, buttons, en ? "Close" : "إغلاق", "#A0A0A0", null);
        close.setOnClickListener(v -> dialog.dismiss());
        dialog.show();
    }

    private static Dialog createDialog(Activity activity, View root, String lang) {
        Dialog dialog = new Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        root.setLayoutDirection("en".equals(lang) ? View.LAYOUT_DIRECTION_LTR : View.LAYOUT_DIRECTION_RTL);
        dialog.setContentView(root);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.65f);
        }
        dialog.setCancelable(true);
        return dialog;
    }

    /** Wraps only this helper's dialog content, leaving the shared base layout untouched for other dialogs. */
    private static LinearLayout makeScrollableContent(Activity activity, View root) {
        ConstraintLayout container = (ConstraintLayout) root;
        LinearLayout content = root.findViewById(R.id.mainContentWrapper);
        if (content == null) return null;

        ConstraintLayout.LayoutParams oldParams = (ConstraintLayout.LayoutParams) content.getLayoutParams();
        ConstraintLayout.LayoutParams scrollParams = new ConstraintLayout.LayoutParams(oldParams);
        android.util.DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
        boolean landscape = metrics.widthPixels > metrics.heightPixels;
        int horizontalMargin = dp(activity, landscape ? 40 : 32);
        int verticalMargin = dp(activity, landscape ? 20 : 32);
        int availableWidth = Math.max(dp(activity, 240), metrics.widthPixels - horizontalMargin);
        int maxWidth = dp(activity, landscape ? 520 : 420);
        int cardWidth = Math.min(availableWidth, maxWidth);
        int maxHeight = Math.max(dp(activity, 180), metrics.heightPixels - (2 * verticalMargin));

        int contentIndex = container.indexOfChild(content);
        container.removeView(content);
        MaxHeightScrollView scrollView = new MaxHeightScrollView(activity);
        scrollView.setId(R.id.mainContentWrapper); // Preserve constraints used by the glass card and border.
        scrollView.setFillViewport(false);
        scrollView.setVerticalScrollBarEnabled(false);
        scrollView.setHorizontalScrollBarEnabled(false);
        scrollView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scrollView.setClipToPadding(false);
        scrollView.setMaxHeightPx(maxHeight);
        content.setId(View.generateViewId());
        content.setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8));
        setBottomMargin(titleOf(root), dp(activity, 6));
        setBottomMargin(descriptionOf(root), dp(activity, 8));

        scrollParams.width = cardWidth;
        scrollParams.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        scrollParams.topMargin = verticalMargin;
        scrollParams.bottomMargin = verticalMargin;
        scrollView.setLayoutParams(scrollParams);
        scrollView.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        container.addView(scrollView, contentIndex);

        setCardWidth(root.findViewById(R.id.blurCenterWindow), cardWidth);
        setCardWidth(root.findViewById(R.id.centerMovingBorder), cardWidth);
        return content;
    }

    private static LinearLayout findScrollableContent(View root) {
        View wrapper = root.findViewById(R.id.mainContentWrapper);
        if (wrapper instanceof ScrollView && ((ScrollView) wrapper).getChildAt(0) instanceof LinearLayout) {
            return (LinearLayout) ((ScrollView) wrapper).getChildAt(0);
        }
        return null;
    }

    private static void setMarketingBullets(Activity activity, LinearLayout content,
                                            TextView description, boolean en) {
        description.setVisibility(View.GONE);
        LinearLayout bullets = new LinearLayout(activity);
        bullets.setOrientation(LinearLayout.VERTICAL);
        bullets.setGravity(Gravity.CENTER_HORIZONTAL);
        String[] lines = en
                ? new String[]{"✨ Browse and download ad-free", "⚡ Enjoy uninterrupted playing", "🛡️ Cancel anytime in Google Play"}
                : new String[]{"✨ تصفح وحمّل بدون إعلانات", "⚡ عزف متواصل بلا إعلانات", "🛡️ ألغِ الاشتراك بأي وقت"};
        for (int i = 0; i < lines.length; i++) {
            TextView line = new TextView(activity);
            line.setText(lines[i]);
            line.setTextColor(Color.WHITE);
            line.setTextSize(12.5f);
            line.setGravity(Gravity.CENTER);
            line.setSingleLine(true);
            line.setEllipsize(android.text.TextUtils.TruncateAt.END);
            line.setLineSpacing(0f, 1f);
            LinearLayout.LayoutParams lineParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bullets.addView(line, lineParams);
        }
        int descriptionIndex = content.indexOfChild(description);
        LinearLayout.LayoutParams bulletsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bulletsParams.bottomMargin = dp(activity, 4);
        content.addView(bullets, Math.max(0, descriptionIndex), bulletsParams);
    }

    private static TextView titleOf(View root) { return root.findViewById(R.id.tvDialogTitle); }
    private static TextView descriptionOf(View root) { return root.findViewById(R.id.tvDialogDescription); }

    private static void setBottomMargin(View view, int marginPx) {
        if (view == null || !(view.getLayoutParams() instanceof LinearLayout.LayoutParams)) return;
        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) view.getLayoutParams();
        params.bottomMargin = marginPx;
        view.setLayoutParams(params);
    }

    private static void setCardWidth(View view, int widthPx) {
        if (view == null || !(view.getLayoutParams() instanceof ConstraintLayout.LayoutParams)) return;
        ConstraintLayout.LayoutParams params = (ConstraintLayout.LayoutParams) view.getLayoutParams();
        params.width = widthPx;
        view.setLayoutParams(params);
    }

    private static TextView addButton(Activity activity, LinearLayout container, String label, String color, View.OnClickListener listener) {
        View button = LayoutInflater.from(activity).inflate(R.layout.item_dialog_button, container, false);
        button.setPadding(button.getPaddingLeft(), button.getPaddingTop(), button.getPaddingRight(), dp(activity, 6));
        TextView text = button.findViewById(R.id.tvButtonText);
        text.setText(label); text.setTextColor(Color.parseColor(color));
        container.addView(button);
        button.setOnClickListener(v -> {
            if (listener != null) listener.onClick(v);
            else text.performClick();
        });
        return text;
    }

    private static TextView addCardButton(Activity activity, LinearLayout row, String label,
                                          String color, boolean purchaseButton) {
        View card = LayoutInflater.from(activity).inflate(R.layout.item_dialog_button, row, false);
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(0, dp(activity, 76), 1f);
        int gap = dp(activity, 3);
        cardParams.leftMargin = gap;
        cardParams.rightMargin = gap;
        card.setLayoutParams(cardParams);
        card.setPadding(card.getPaddingLeft(), card.getPaddingTop(), card.getPaddingRight(), dp(activity, 4));

        View capsule = card.findViewById(R.id.blurButtonContainer);
        if (capsule != null) {
            FrameLayout.LayoutParams capsuleParams = (FrameLayout.LayoutParams) capsule.getLayoutParams();
            capsuleParams.width = ViewGroup.LayoutParams.MATCH_PARENT;
            capsuleParams.height = dp(activity, 68);
            capsuleParams.gravity = Gravity.CENTER;
            capsule.setLayoutParams(capsuleParams);
        }
        TextView text = card.findViewById(R.id.tvButtonText);
        text.setText(label);
        text.setTextColor(Color.parseColor(color));
        text.setTextSize(purchaseButton ? 11.5f : 12f);
        text.setSingleLine(false);
        text.setMaxLines(2);
        text.setGravity(Gravity.CENTER);
        text.setEllipsize(android.text.TextUtils.TruncateAt.END);
        card.setOnClickListener(v -> text.performClick());
        row.addView(card, cardParams);
        return text;
    }

    private static int dp(Activity activity, int value) { return (int) (value * activity.getResources().getDisplayMetrics().density + 0.5f); }

    private static final class MaxHeightScrollView extends ScrollView {
        private int maxHeightPx;

        MaxHeightScrollView(Activity activity) { super(activity); }

        void setMaxHeightPx(int maxHeightPx) { this.maxHeightPx = maxHeightPx; }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (maxHeightPx > 0) {
                int parentHeight = MeasureSpec.getSize(heightMeasureSpec);
                int cappedHeight = Math.min(maxHeightPx, parentHeight > 0 ? parentHeight : maxHeightPx);
                heightMeasureSpec = MeasureSpec.makeMeasureSpec(cappedHeight, MeasureSpec.AT_MOST);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }
}
