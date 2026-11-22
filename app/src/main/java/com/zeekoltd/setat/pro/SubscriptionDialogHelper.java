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
import android.widget.ImageView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;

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
        Dialog dialog = createDialog(activity, root, lang);
        MovingBorderView border = root.findViewById(R.id.centerMovingBorder);
        if (border != null) { border.setCornerRadius(14f); border.setGlowColor("#FFD700"); border.setContinuousMode(true); }

        LinearLayout content = root.findViewById(R.id.mainContentWrapper);
        TextView title = root.findViewById(R.id.tvDialogTitle);
        TextView description = root.findViewById(R.id.tvDialogDescription);
        title.setVisibility(View.VISIBLE);
        title.setText(en ? "Upgrade to VIP Experience 👑" : "ارتقِ بتجربتك إلى VIP 👑");
        title.setTextColor(Color.parseColor("#FFD700"));
        description.setVisibility(View.VISIBLE);
        description.setText(en
                ? "Enjoy a pure, uninterrupted musical experience!\n\n✨ Browse & download all sets completely ad-free\n⚡ Faster performance with zero ad loading\n🎹 Full focus and comfort while exploring & playing\n🛡️ Cancel anytime in Google Play"
                : "استمتع بعزف وتصفح احترافي بدون أي مقاطعة!\n\n✨ تصفح وتحميل جميع السيتات بدون إعلانات نهائياً\n⚡ سرعة أعلى وأداء أخف للتطبيق بدون تحميل الإعلانات\n🎹 تركيز كامل وراحة تامة أثناء الاستكشاف والعزف\n🛡️ ألغِ الاشتراك في أي وقت من Google Play");
        description.setTextSize(14);
        description.setGravity(Gravity.CENTER);
        ImageView icon = new ImageView(activity);
        icon.setImageResource(R.drawable.ic_remove_ads);
        icon.setColorFilter(Color.parseColor("#FFD700"));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(activity, 46), dp(activity, 46));
        iconParams.gravity = Gravity.CENTER;
        iconParams.bottomMargin = dp(activity, 10);
        content.addView(icon, 0, iconParams);
        LinearLayout buttons = root.findViewById(R.id.dialogDynamicContainer);
        buttons.setVisibility(View.VISIBLE);
        TextView subscribeText = addButton(activity, buttons, en ? "Loading price…" : "جاري تحميل السعر…", "#FFD700", null);
        subscribeText.setTextSize(13);
        subscribeText.setSingleLine(true);
        subscribeText.setEllipsize(android.text.TextUtils.TruncateAt.END);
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

        TextView restoreText = addButton(activity, buttons, en ? "Restore Purchases" : "استعادة المشتريات", "#00FFFF", null);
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
        compliance.setText(en ? "Auto-renewable monthly subscription via Google Play. Cancel anytime in Play Store settings."
                : "اشتراك شهري يتجدد تلقائياً عبر Google Play. يمكنك الإلغاء في أي وقت من إعدادات متجر Play.");
        compliance.setTextColor(Color.parseColor("#B3FFFFFF"));
        compliance.setTextSize(11);
        compliance.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams complianceParams = new LinearLayout.LayoutParams(-1, -2);
        complianceParams.topMargin = dp(activity, 4);
        buttons.addView(compliance, complianceParams);
        dialog.show();

        SubscriptionManager.getInstance().fetchCurrentOffering((offering, pkg) -> {
            if (!dialog.isShowing() || activity.isFinishing()) return;
            if (pkg == null) {
                subscribeText.setText(en ? "Plan activating — try later" : "الباقة قيد التفعيل — حاول لاحقاً");
                selected[0] = null;
                return;
            }
            selected[0] = pkg;
            String price = pkg.getProduct().getPrice().getFormatted();
            subscribeText.setText(en ? "Subscribe Now — " + price + " / month" : "اشترك الآن — " + price + " / شهرياً");
        });
    }

    public static void showActiveMembership(@NonNull Activity activity, @NonNull String lang) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        boolean en = "en".equals(lang);
        View root = LayoutInflater.from(activity).inflate(R.layout.dialog_base_glass, null, false);
        Dialog dialog = createDialog(activity, root, lang);
        MovingBorderView border = root.findViewById(R.id.centerMovingBorder);
        if (border != null) { border.setCornerRadius(14f); border.setGlowColor("#FFD700"); border.setContinuousMode(true); }
        LinearLayout content = root.findViewById(R.id.mainContentWrapper);
        ImageView icon = new ImageView(activity);
        icon.setImageResource(R.drawable.ic_remove_ads);
        icon.setColorFilter(Color.parseColor("#FFD700"));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(activity, 46), dp(activity, 46));
        iconParams.gravity = Gravity.CENTER;
        iconParams.bottomMargin = dp(activity, 10);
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

    private static TextView addButton(Activity activity, LinearLayout container, String label, String color, View.OnClickListener listener) {
        View button = LayoutInflater.from(activity).inflate(R.layout.item_dialog_button, container, false);
        TextView text = button.findViewById(R.id.tvButtonText);
        text.setText(label); text.setTextColor(Color.parseColor(color));
        container.addView(button);
        button.setOnClickListener(v -> {
            if (listener != null) listener.onClick(v);
            else text.performClick();
        });
        return text;
    }

    private static int dp(Activity activity, int value) { return (int) (value * activity.getResources().getDisplayMetrics().density + 0.5f); }
}
