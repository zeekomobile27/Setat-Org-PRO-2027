package com.zeekoltd.setat.pro;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import com.yandex.mobile.ads.common.ImpressionData;
import com.yandex.mobile.ads.common.YandexAds;
import org.json.JSONObject;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Temporary local-only diagnostics for the minified internal test APK. */
final class AdsDiagnosticReport {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int MAX_EVENTS = 100;
    private static final String[] NETWORKS = {
            "Yandex", "AdMob", "Unity Ads", "InMobi", "Pangle", "Mintegral", "BIGO Ads"
    };
    private static final String[] VERSIONS = {
            "core 8.7.0", "adapter 1.6.0.0 (Next-Gen)", "adapter 4.20.0.2",
            "adapter 11.4.1.2", "adapter 8.3.0.4.0", "adapter 17.1.81.2", "adapter 6.2.0.0"
    };
    private static final ArrayDeque<String> events = new ArrayDeque<>();
    private static final Map<String, Integer> impressions = new LinkedHashMap<>();
    private static WeakReference<Activity> host = new WeakReference<>(null);
    private static WeakReference<AlertDialog> reportDialog = new WeakReference<>(null);
    private static long startedAt;
    private static long captureGeneration;
    private static String initState = "NOT STARTED / no callback captured";
    private static boolean autoShown;
    private static boolean captureEnabled;

    private AdsDiagnosticReport() { }

    private static boolean eligible(Activity activity) {
        return activity != null && !activity.isFinishing() && !activity.isDestroyed()
                && AdsConsentManager.isAccepted(activity)
                && SubscriptionManager.getInstance().isStatusResolved()
                && !SubscriptionManager.getInstance().isProActive();
    }

    private static boolean foreground(Activity activity) {
        return activity instanceof LifecycleOwner
                && ((LifecycleOwner) activity).getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED);
    }

    static void initStarted(Activity activity) {
        if (!eligible(activity)) return;
        final long generation;
        synchronized (AdsDiagnosticReport.class) {
            generation = ++captureGeneration;
            captureEnabled = true;
            host = new WeakReference<>(activity);
            startedAt = SystemClock.elapsedRealtime();
            initState = "STARTED / waiting for Yandex callback";
        }
        // Reports a missing callback; never retries or initializes a network.
        MAIN.postDelayed(() -> {
            synchronized (AdsDiagnosticReport.class) {
                if (!captureEnabled || generation != captureGeneration || !initState.startsWith("STARTED")) return;
                initState = "NO CALLBACK AFTER 10s (not proof of initialization failure)";
            }
            record("INIT", "callback not received within 10 seconds");
            maybeShowAutomatically(host.get());
        }, 10_000L);
    }

    static void initFinished(Activity activity, boolean success) {
        if (!eligible(activity)) return;
        synchronized (AdsDiagnosticReport.class) {
            if (!captureEnabled) return;
            initState = success ? "YANDEX CALLBACK RECEIVED" : "SYNCHRONOUS INITIALIZATION ERROR";
            host = new WeakReference<>(activity);
        }
        MAIN.post(() -> maybeShowAutomatically(activity));
    }

    static void observeExistingInitialization(Activity activity) {
        if (!eligible(activity)) return;
        synchronized (AdsDiagnosticReport.class) {
            if (captureEnabled) return;
            ++captureGeneration;
            captureEnabled = true;
            startedAt = SystemClock.elapsedRealtime();
            host = new WeakReference<>(activity);
            initState = "ALREADY INITIALIZED / helper state (no new callback)";
        }
        record("INIT", "existing SDK initialization reused");
        MAIN.post(() -> maybeShowAutomatically(activity));
    }

    static void clear() {
        synchronized (AdsDiagnosticReport.class) {
            ++captureGeneration;
            captureEnabled = false;
            events.clear();
            impressions.clear();
            startedAt = 0L;
            initState = "NOT STARTED / capture cleared";
            autoShown = false;
            host = new WeakReference<>(null);
        }
        MAIN.post(() -> {
            AlertDialog dialog = reportDialog.get();
            if (dialog != null && dialog.isShowing()) dialog.dismiss();
        });
    }

    static synchronized void record(String event, String detail) {
        if (!captureEnabled || !SubscriptionManager.getInstance().isStatusResolved()
                || SubscriptionManager.getInstance().isProActive()) return;
        // Do not retain SDK error payloads, URLs, identifiers or raw impression JSON.
        String safe = detail == null ? "" : detail;
        int descriptionAt = safe.indexOf(", description=");
        if (descriptionAt >= 0) safe = safe.substring(0, descriptionAt);
        if (safe.startsWith("category=")) {
            // Only the error category and a short numeric/symbolic code are exported.
            safe = safe.matches("category=[A-Z_]+, code=[A-Za-z0-9_+-]{1,50}")
                    ? safe : safe.split(",", 2)[0] + ", code=NOT_EXPORTED";
        }
        if (event.endsWith("SHOW_FAIL") || event.endsWith("REQUEST_FAIL") || event.equals("INIT_FAIL")) {
            // Arbitrary SDK descriptions can include request identifiers.
            safe = safe.matches("[A-Za-z_$][A-Za-z0-9_$]{0,70}") ? safe : "SDK reported an error; see official panel report";
        }
        if (safe.length() > 200) safe = safe.substring(0, 200);
        if (events.size() >= MAX_EVENTS) events.removeFirst();
        events.addLast(String.format(Locale.US, "+%.3fs %s | %s",
                Math.max(0L, SystemClock.elapsedRealtime() - startedAt) / 1000.0, event, safe));
    }

    static void impression(String format, ImpressionData data) {
        String name = "UNREPORTED";
        try {
            if (data != null && data.getRawData() != null) {
                JSONObject network = new JSONObject(data.getRawData()).optJSONObject("network");
                if (network != null) name = canonicalName(network.optString("name", ""));
            }
        } catch (Exception ignored) { }
        synchronized (AdsDiagnosticReport.class) {
            if (!captureEnabled || SubscriptionManager.getInstance().isProActive()) return;
            Integer previous = impressions.get(name);
            impressions.put(name, previous == null ? 1 : previous + 1);
            record(format + "_IMPRESSION", "network=" + name);
        }
    }

    private static String canonicalName(String name) {
        String s = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (s.contains("yandex")) return "Yandex";
        if (s.contains("admob") || s.contains("google")) return "AdMob";
        if (s.contains("unity")) return "Unity Ads";
        if (s.contains("inmobi")) return "InMobi";
        if (s.contains("pangle") || s.contains("bytedance")) return "Pangle";
        if (s.contains("mintegral") || s.contains("mbridge")) return "Mintegral";
        if (s.contains("bigo")) return "BIGO Ads";
        return "UNREPORTED / OTHER";
    }

    static void maybeShowAutomatically(Activity activity) {
        if (!(activity instanceof MainActivity) || !eligible(activity)
                || !foreground(activity) || !activity.hasWindowFocus()) return;
        synchronized (AdsDiagnosticReport.class) {
            if (autoShown || !captureEnabled || initState.startsWith("STARTED")) return;
            autoShown = true;
        }
        show(activity);
    }

    private static synchronized String snapshot(Activity activity) {
        StringBuilder text = new StringBuilder("SETAT | YANDEX MEDIATION TEST\n");
        text.append("Package: ").append(activity.getPackageName()).append('\n');
        try {
            android.content.pm.PackageInfo p = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            text.append("Version: ").append(p.versionName).append(" / ")
                    .append(Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode).append('\n');
        } catch (Exception ignored) { }
        text.append("Android API: ").append(Build.VERSION.SDK_INT).append('\n');
        text.append("Declared build: minify=true; resource shrinking=false\n");
        text.append("Consent (app): ").append(AdsConsentManager.getState(activity)).append('\n');
        text.append("VIP resolved: ").append(SubscriptionManager.getInstance().isStatusResolved()).append('\n');
        text.append("VIP active: ").append(SubscriptionManager.getInstance().isProActive()).append('\n');
        text.append("Yandex helper initialized: ").append(YandexAdsHelper.isInitialized()).append('\n');
        text.append("Initialization callback: ").append(initState).append("\n\n");
        text.append("NETWORKS (declared dependencies; not per-network init results)\n");
        for (int i = 0; i < NETWORKS.length; i++) {
            String name = NETWORKS[i];
            int count = impressions.containsKey(name) ? impressions.get(name) : 0;
            text.append(name).append(" | ").append(VERSIONS[i]).append(" | observed impressions: ")
                    .append(count).append(" | ")
                    .append(count > 0 ? "served an ad in this session" : "individual initialization UNKNOWN")
                    .append('\n');
        }
        text.append("\nYandex callback does not establish individual adapter initialization.\n");
        text.append("Open Official Yandex Panel for actual integration statuses, versions, privacy flags and exported SDK logs.\n");
        text.append("Zero impressions does not mean a network failed.\n\nEVENTS (this process, up to 100)\n");
        for (String event : events) text.append(event).append('\n');
        if (events.isEmpty()) text.append("No events captured.\n");
        return text.toString();
    }

    static void show(Activity activity) {
        if (!eligible(activity) || !foreground(activity)) return;
        if (YandexAdsHelper.isInitialized()) observeExistingInitialization(activity);
        AlertDialog existing = reportDialog.get();
        if (existing != null && existing.isShowing()) return;
        final boolean english = "en".equals(activity.getSharedPreferences("app_prefs", Context.MODE_PRIVATE).getString("app_language", "ar"));
        ScrollView scroll = new ScrollView(activity);
        TextView text = new TextView(activity);
        int padding = Math.round(16 * activity.getResources().getDisplayMetrics().density);
        text.setPadding(padding, padding, padding, padding);
        text.setTextSize(12f);
        text.setTextIsSelectable(true);
        text.setTextDirection(android.view.View.TEXT_DIRECTION_LTR);
        text.setTypeface(android.graphics.Typeface.MONOSPACE);
        text.setText(snapshot(activity));
        scroll.addView(text);
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        android.widget.Button refresh = new android.widget.Button(activity);
        refresh.setText(english ? "Refresh report" : "تحديث التقرير");
        refresh.setOnClickListener(v -> { if (eligible(activity)) text.setText(snapshot(activity)); });
        body.addView(refresh, new LinearLayout.LayoutParams(-1, -2));
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(english ? "Ad integration report (test)" : "تقرير فحص الإعلانات (اختبار)")
                .setView(body)
                .setPositiveButton(english ? "Copy" : "نسخ", null)
                .setNeutralButton(english ? "Yandex panel" : "لوحة ياندكس", null)
                .setNegativeButton(english ? "Close" : "إغلاق", null)
                .create();
        autoShown = true;
        reportDialog = new WeakReference<>(dialog);
        try {
            dialog.show();
            if (dialog.getWindow() != null) dialog.getWindow().setLayout(-1, Math.min(activity.getResources().getDisplayMetrics().heightPixels * 4 / 5,
                    Math.round(620 * activity.getResources().getDisplayMetrics().density)));
        } catch (RuntimeException ignored) { return; }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (!eligible(activity)) { dialog.dismiss(); return; }
            ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null) {
                String report = snapshot(activity);
                text.setText(report);
                clipboard.setPrimaryClip(ClipData.newPlainText("Setat ad diagnostics", report));
                Toast.makeText(activity, english ? "Report copied" : "تم نسخ التقرير", Toast.LENGTH_SHORT).show();
            }
        });
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            if (!eligible(activity)) { dialog.dismiss(); return; }
            if (!YandexAdsHelper.isInitialized()) {
                Toast.makeText(activity, english ? "Yandex initialization not confirmed" : "لم تُؤكد تهيئة ياندكس بعد", Toast.LENGTH_SHORT).show();
                return;
            }
            dialog.dismiss();
            try { YandexAds.showDebugPanel(activity); }
            catch (RuntimeException | LinkageError e) {
                Toast.makeText(activity, english ? "Yandex panel unavailable" : "تعذر فتح لوحة ياندكس", Toast.LENGTH_SHORT).show();
            }
        });
    }
}
