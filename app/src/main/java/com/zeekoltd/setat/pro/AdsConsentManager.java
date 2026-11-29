package com.zeekoltd.setat.pro;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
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
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Stores a separate, explicit advertising-data choice. */
public final class AdsConsentManager {
    public enum State { UNKNOWN, ACCEPTED, DECLINED }

    private static final String PREFS = "app_prefs";
    private static final String STATE_KEY = "ads_consent_state_v1";
    private static final String VERSION_KEY = "ads_consent_text_version";
    private static final String TIMESTAMP_KEY = "ads_consent_recorded_at";
    private static final int TEXT_VERSION = 1;

    private AdsConsentManager() { }

    public static State getState(Context context) {
        // Deliberately ignore the obsolete yandex_ads_consent boolean. It was not
        // recorded through an explicit choice in this app and cannot prove consent.
        android.content.SharedPreferences preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (preferences.contains("yandex_ads_consent")) {
            preferences.edit().remove("yandex_ads_consent").apply();
        }
        if (preferences.getInt(VERSION_KEY, 0) != TEXT_VERSION
                || preferences.getLong(TIMESTAMP_KEY, 0L) <= 0L) return State.UNKNOWN;
        String raw = preferences.getString(STATE_KEY, State.UNKNOWN.name());
        try { return State.valueOf(raw); }
        catch (RuntimeException ignored) { return State.UNKNOWN; }
    }

    public static boolean isAccepted(Context context) { return getState(context) == State.ACCEPTED; }
    public static int getTextVersion(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(VERSION_KEY, 0);
    }
    public static long getRecordedAt(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(TIMESTAMP_KEY, 0L);
    }

    public static void saveChoice(Context context, State state) {
        if (state == null || state == State.UNKNOWN) return;
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(STATE_KEY, state.name())
                .putInt(VERSION_KEY, TEXT_VERSION)
                .putLong(TIMESTAMP_KEY, System.currentTimeMillis())
                .remove("yandex_ads_consent")
                .apply();
    }

    public static void showDialog(Activity activity, String language, Runnable onChoiceChanged) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final boolean english = "en".equals(language);
        final float d = activity.getResources().getDisplayMetrics().density;
        Dialog dialog = new Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View base = LayoutInflater.from(activity).inflate(R.layout.dialog_base_glass, null);
        dialog.setContentView(base);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setDimAmount(0.70f);
        }
        MovingBorderView border = base.findViewById(R.id.centerMovingBorder);
        if (border != null) {
            border.setCornerRadius(14f);
            border.setGlowColor("#00FFFF");
            border.setContinuousMode(true);
        }
        TextView title = base.findViewById(R.id.tvDialogTitle);
        if (title != null) {
            title.setVisibility(View.VISIBLE);
            title.setText(english ? "Advertising Privacy" : "خصوصية الإعلانات");
        }
        LinearLayout content = base.findViewById(R.id.dialogDynamicContainer);
        if (content == null) return;
        ViewGroup parent = (ViewGroup) content.getParent();
        int contentIndex = parent.indexOfChild(content);
        parent.removeView(content);
        final int maxHeight = Math.min((int) (440 * d),
                (int) (activity.getResources().getDisplayMetrics().heightPixels * 0.68f));
        ScrollView scroll = new ScrollView(activity) {
            @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int parentLimit = MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED
                        ? maxHeight : MeasureSpec.getSize(heightMeasureSpec);
                int heightLimit = Math.min(maxHeight, parentLimit > 0 ? parentLimit : maxHeight);
                super.onMeasure(widthMeasureSpec,
                        MeasureSpec.makeMeasureSpec(heightLimit, MeasureSpec.AT_MOST));
            }
        };
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        parent.addView(scroll, contentIndex, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        State current = getState(activity);
        String choice = current == State.ACCEPTED
                ? (english ? "Current choice: Accepted" : "اختيارك الحالي: موافق")
                : current == State.DECLINED
                ? (english ? "Current choice: Declined" : "اختيارك الحالي: رفض")
                : (english ? "Current choice: Not selected" : "اختيارك الحالي: لم تحدد بعد");
        TextView message = new TextView(activity);
        message.setText(english
                ? "You can access exclusive sets and themes through rewarded ads or a VIP subscription.\n"
                + "We ask your permission for our advertising partners to use device and ad interaction data to select, personalize, and measure ads.\n"
                + "You can change your choice at any time in Advertising Privacy in your profile. For details about data and partners, review our Privacy Policy.\n" + choice
                : "يمكنك الوصول إلى السيتات والثيمات الحصرية من خلال مشاهدة إعلانات المكافأة أو الاشتراك في VIP.\n"
                + "نطلب موافقتك على استخدام شركائنا الإعلانيين لبيانات الجهاز والتفاعل مع الإعلانات لاختيار الإعلانات وتخصيصها وقياس أدائها.\n"
                + "يمكنك تغيير اختيارك في أي وقت من خصوصية الإعلانات في الملف الشخصي. لمعرفة تفاصيل البيانات والشبكات، راجع سياسة الخصوصية.\n" + choice);
        message.setTextColor(Color.WHITE);
        message.setTextSize(13.5f);
        message.setGravity(Gravity.CENTER);
        message.setLineSpacing(0, 1.0f);
        LinearLayout.LayoutParams messageParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        messageParams.setMargins(0, 0, 0, (int) (8 * d));
        content.addView(message, messageParams);

        addButton(activity, content, english ? "Accept" : "أوافق", () -> {
            saveChoice(activity, State.ACCEPTED);
            dialog.dismiss();
            YandexAdsHelper.onConsentChanged(activity);
            if (onChoiceChanged != null) onChoiceChanged.run();
        });
        addButton(activity, content, english ? "Decline" : "أرفض", () -> {
            saveChoice(activity, State.DECLINED);
            dialog.dismiss();
            YandexAdsHelper.onConsentChanged(activity);
            if (onChoiceChanged != null) onChoiceChanged.run();
        });
        addButton(activity, content, english ? "Privacy Policy" : "سياسة الخصوصية", () -> {
            try { activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.zeekoltd.com/privacy.html"))); }
            catch (RuntimeException ignored) { }
        });
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnCancelListener(ignored -> {
            // Back closes the prompt without recording a choice. Initial setup can continue;
            // ads and exclusive downloads remain gated until an explicit choice is saved.
            if (onChoiceChanged != null) onChoiceChanged.run();
        });
        dialog.show();
    }

    private static void addButton(Activity activity, LinearLayout parent, String label, Runnable action) {
        View button = LayoutInflater.from(activity).inflate(R.layout.item_dialog_button, parent, false);
        TextView text = button.findViewById(R.id.tvButtonText);
        if (text != null) text.setText(label);
        button.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = (int) (5 * activity.getResources().getDisplayMetrics().density);
        parent.addView(button, params);
    }
}
