package com.zeekoltd.setat.pro;

import android.app.Activity;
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

import androidx.annotation.NonNull;
import androidx.constraintlayout.widget.ConstraintLayout;

import com.revenuecat.purchases.Package;
import com.revenuecat.purchases.PurchasesError;

public final class SubscriptionDialogHelper {
    private static final String PLAY_SUBSCRIPTIONS_URL = "https://play.google.com/store/account/subscriptions";
    private SubscriptionDialogHelper() { }

    public static void show(@NonNull Activity activity, @NonNull String lang) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (SubscriptionManager.getInstance().isProActive()) {
            showActiveMembership(activity, lang);
            return;
        }
        final boolean en = "en".equals(lang);
        View root = LayoutInflater.from(activity).inflate(R.layout.dialog_base_glass, null, false);
        LinearLayout content = makeScrollableContent(activity, root);
        Dialog dialog = createDialog(activity, root, lang);
        MovingBorderView border = root.findViewById(R.id.centerMovingBorder);
        if (border != null) { border.setCornerRadius(14f); border.setGlowColor("#FFD700"); border.setContinuousMode(true); }

        TextView title = root.findViewById(R.id.tvDialogTitle);
        TextView description = root.findViewById(R.id.tvDialogDescription);
        title.setVisibility(View.VISIBLE);
        title.setText(en ? "Upgrade to VIP 👑" : "ارتقِ بتجربتك إلى VIP 👑");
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
        TextView subscribeText = addCardButton(activity, purchaseRow,
                en ? "Subscribe Now\nLoading price…" : "اشترك الآن\nجاري تحميل السعر…", "#FFD700", true);
        ProgressBar progress = new ProgressBar(activity);
        progress.setIndeterminate(true);
        progress.setVisibility(View.GONE);
        if (subscribeText.getParent() instanceof FrameLayout) {
            FrameLayout buttonContent = (FrameLayout) subscribeText.getParent();
            FrameLayout.LayoutParams progressParams = new FrameLayout.LayoutParams(
                    dp(activity, 18), dp(activity, 18), Gravity.END | Gravity.CENTER_VERTICAL);
            progressParams.rightMargin = dp(activity, 14);
            buttonContent.addView(progress, progressParams);
        }

        final Package[] selected = {null};
        subscribeText.setOnClickListener(v -> {
            Package pkg = selected[0];
            if (pkg == null) {
                Toast.makeText(activity, en ? "Subscription plan is being activated, please try again later" : "باقة الاشتراك قيد التفعيل حالياً، يرجى المحاولة لاحقاً", Toast.LENGTH_LONG).show();
                return;
            }
            subscribeText.setEnabled(false);
            progress.setVisibility(View.VISIBLE);
            SubscriptionManager.getInstance().purchaseMonthlyPackage(activity, pkg, new SubscriptionManager.PurchaseResultListener() {
                @Override public void onSuccess(boolean active) {
                    progress.setVisibility(View.GONE);
                    subscribeText.setEnabled(true);
                    if (!active) {
                        Toast.makeText(activity, en ? "Purchase is being verified. Please check again shortly." : "يجري التحقق من الشراء. يرجى إعادة المحاولة بعد قليل.", Toast.LENGTH_LONG).show();
                        return;
                    }
                    dialog.dismiss();
                    AdFreePromoManager.markPurchased(activity);
                    showPurchaseSuccess(activity, en);
                }
                @Override public void onError(@NonNull PurchasesError error, boolean userCancelled) {
                    progress.setVisibility(View.GONE);
                    subscribeText.setEnabled(true);
                    if (!userCancelled) Toast.makeText(activity, en ? "Purchase could not be completed. Please try again." : "تعذر إكمال الشراء. يرجى المحاولة مرة أخرى.", Toast.LENGTH_LONG).show();
                }
                @Override public void onUnavailable() {
                    progress.setVisibility(View.GONE);
                    subscribeText.setEnabled(true);
                    Toast.makeText(activity, en ? "Purchases are temporarily unavailable. Please try again." : "الشراء غير متاح مؤقتاً. يرجى المحاولة لاحقاً.", Toast.LENGTH_LONG).show();
                }
            });
        });

        TextView restoreText = addCardButton(activity, purchaseRow,
                en ? "Restore\nPurchases" : "استعادة\nالمشتريات", "#00FFFF", false);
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
        TextView later = addButton(activity, buttons, en ? "Maybe Later" : "لاحقاً", "#A0A0A0", null);
        later.setOnClickListener(v -> { AdFreePromoManager.markLater(activity); dialog.dismiss(); });
        TextView compliance = new TextView(activity);
        compliance.setText(en ? "Auto-renewable monthly plan via Google Play."
                : "اشتراك شهري يتجدد تلقائياً عبر Google Play.");
        compliance.setTextColor(Color.parseColor("#B3FFFFFF"));
        compliance.setTextSize(10);
        compliance.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams complianceParams = new LinearLayout.LayoutParams(-1, -2);
        complianceParams.topMargin = dp(activity, 4);
        buttons.addView(compliance, complianceParams);
        dialog.show();

        SubscriptionManager.getInstance().fetchCurrentOffering((offering, pkg) -> {
            if (!dialog.isShowing() || activity.isFinishing()) return;
            if (pkg == null) {
                subscribeText.setText(en ? "Plan activating\nTry again later" : "الباقة قيد التفعيل\nحاول لاحقاً");
                selected[0] = null;
                return;
            }
            selected[0] = pkg;
            String price = pkg.getProduct().getPrice().getFormatted();
            subscribeText.setText(en ? "Subscribe Now\n" + price + " / month" : "اشترك الآن\n" + price + " / شهرياً");
        });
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
        if (activity.isFinishing() || activity.isDestroyed()) return;
        View root = LayoutInflater.from(activity).inflate(R.layout.dialog_base_glass, null, false);
        makeScrollableContent(activity, root);
        Dialog dialog = createDialog(activity, root, en ? "en" : "ar");
        MovingBorderView border = root.findViewById(R.id.centerMovingBorder);
        if (border != null) { border.setCornerRadius(14f); border.setGlowColor("#FFD700"); border.setContinuousMode(true); }
        TextView title = root.findViewById(R.id.tvDialogTitle);
        title.setVisibility(View.VISIBLE);
        title.setText(en ? "VIP Activated! 👑" : "تم تفعيل عضوية VIP بنجاح! 👑");
        title.setTextColor(Color.parseColor("#FFD700"));
        TextView description = root.findViewById(R.id.tvDialogDescription);
        description.setVisibility(View.VISIBLE);
        description.setText(en ? "Enjoy an ad-free experience. Thank you for your support!" : "استمتع بالتطبيق بدون إعلانات. شكراً لدعمك!");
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
                ? new String[]{"✨ Browse & download 100% ad-free", "⚡ Faster speed & pure playing focus", "🛡️ Cancel anytime via Google Play"}
                : new String[]{"✨ تصفح وتحميل بدون أي إعلانات", "⚡ أداء أسرع وتركيز كامل أثناء العزف", "🛡️ إلغاء الاشتراك بأي وقت من Google Play"};
        for (int i = 0; i < lines.length; i++) {
            TextView line = new TextView(activity);
            line.setText(lines[i]);
            line.setTextColor(Color.WHITE);
            line.setTextSize(12.5f);
            line.setGravity(Gravity.CENTER);
            line.setSingleLine(true);
            line.setEllipsize(android.text.TextUtils.TruncateAt.END);
            line.setLineSpacing(2f * activity.getResources().getDisplayMetrics().density, 1.05f);
            LinearLayout.LayoutParams lineParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i < lines.length - 1) lineParams.bottomMargin = dp(activity, 2);
            bullets.addView(line, lineParams);
        }
        int descriptionIndex = content.indexOfChild(description);
        LinearLayout.LayoutParams bulletsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bulletsParams.bottomMargin = dp(activity, 8);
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
