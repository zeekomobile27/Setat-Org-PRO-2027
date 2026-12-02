package com.zeekoltd.setat.pro;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.yandex.mobile.ads.common.ImpressionData;
import com.yandex.mobile.ads.common.YandexAds;
import org.json.JSONObject;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Developer-only, local, passive diagnostic capture. No additional ad requests. */
final class AdsDiagnosticReport {
    private static final int LIMIT = 500;
    private static final ArrayDeque<String> EVENTS = new ArrayDeque<>();
    private static final Map<String, Integer> COUNTS = new LinkedHashMap<>();
    private static final Map<String, Integer> IMPRESSIONS = new LinkedHashMap<>();
    private static long start = SystemClock.elapsedRealtime();
    private static long sequence;
    private AdsDiagnosticReport() { }

    static boolean isDeveloper() {
        try {
            FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
            return user != null && MainActivity.DEV_UID.equals(user.getUid());
        } catch (RuntimeException unavailable) { return false; }
    }
    private static boolean canCapture(Activity a) {
        return a != null && isDeveloper() && AdsConsentManager.isAccepted(a)
                && SubscriptionManager.getInstance().isStatusResolved()
                && !SubscriptionManager.getInstance().isProActive();
    }
    static synchronized void clear() {
        EVENTS.clear(); COUNTS.clear(); IMPRESSIONS.clear();
        sequence = 0; start = SystemClock.elapsedRealtime();
    }
    private static void increment(Map<String,Integer> map, String key) {
        Integer old = map.get(key); map.put(key, old == null ? 1 : old + 1);
    }
    static synchronized void record(Activity a, String event, String detail) {
        try {
            if (!canCapture(a)) { if (!isDeveloper()) clear(); return; }
            String safe = detail == null ? "" : detail;
            // SDK descriptions may include identifiers or URLs. Export only structured categories/codes.
            int at = safe.indexOf(", description=");
            if (at >= 0) safe = safe.substring(0, at);
            if (safe.startsWith("category=")) {
                if (!safe.matches("category=[A-Z_]+, code=[A-Za-z0-9_+.-]{1,50}")) safe = "SDK error (see official report)";
            } else if (event.endsWith("SHOW_FAIL")) {
                if (!safe.matches("[A-Za-z_$][A-Za-z0-9_$]{0,70}")) safe = "SDK error (see official report)";
            } else if (!safe.matches("[A-Za-z0-9_ .,=()/;-]{0,180}")) {
                safe = "detail not exported";
            }
            increment(COUNTS,event);
            if (EVENTS.size() == LIMIT) EVENTS.removeFirst();
            EVENTS.addLast(String.format(Locale.US,"#%d +%.3fs %s | %s", ++sequence,
                    (SystemClock.elapsedRealtime()-start)/1000.0,event,safe));
        } catch (RuntimeException ignored) { /* Diagnostics must never affect ad delivery. */ }
    }
    private static String networkName(String raw) {
        String n = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (n.contains("yandex")) return "Yandex";
        if (n.contains("admob") || n.equals("google")) return "AdMob";
        if (n.contains("mintegral") || n.contains("mbridge")) return "Mintegral";
        if (n.contains("bigo")) return "BIGO Ads";
        if (n.contains("inmobi")) return "InMobi";
        if (n.contains("pangle") || n.contains("bytedance")) return "Pangle";
        if (n.contains("unity")) return "Unity Ads";
        if (n.contains("moloco")) return "Moloco";
        if (n.contains("chartboost")) return "Chartboost";
        if (n.contains("applovin")) return "AppLovin";
        if (n.contains("liftoff") || n.contains("vungle")) return "Liftoff";
        if (n.contains("mytarget") || n.equals("vk")) return "VK";
        if (n.contains("bidmachine")) return "BidMachine";
        if (n.contains("ironsource") || n.contains("levelplay")) return "ironSource / LevelPlay";
        if (n.contains("digitalturbine") || n.contains("fyber")) return "Digital Turbine";
        if (n.contains("facebook") || n.contains("meta")) return "Meta";
        return "OTHER / UNREPORTED";
    }
    static synchronized void impression(Activity a, String format, ImpressionData data) {
        try {
            if (!canCapture(a)) return;
            String name = "OTHER / UNREPORTED";
            if (data != null && data.getRawData() != null) {
                JSONObject network = new JSONObject(data.getRawData()).optJSONObject("network");
                if (network != null) name = networkName(network.optString("name", ""));
            }
            increment(IMPRESSIONS, name + " | " + format);
            record(a, format + "_IMPRESSION", "network=" + name);
        } catch (Exception ignored) { record(a,format+"_IMPRESSION", "network=UNREPORTED"); }
    }
    private static synchronized String snapshot(Activity a) {
        if (!isDeveloper()) return "Developer account required.";
        StringBuilder b = new StringBuilder("SETAT — LOCAL AD DIAGNOSTICS\n");
        try {
            android.content.pm.PackageInfo p = a.getPackageManager().getPackageInfo(a.getPackageName(),0);
            b.append("Version: ").append(p.versionName).append(" / ")
                    .append(Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode).append('\n');
        } catch (Exception ignored) { }
        b.append("Android API: ").append(Build.VERSION.SDK_INT).append('\n');
        b.append("Consent: ").append(AdsConsentManager.getState(a)).append('\n');
        b.append("VIP resolved: ").append(SubscriptionManager.getInstance().isStatusResolved()).append('\n');
        b.append("VIP active: ").append(SubscriptionManager.getInstance().isProActive()).append('\n');
        b.append("Yandex SDK initialization callback received: ").append(YandexAdsHelper.isInitialized()).append('\n');
        b.append(YandexAdsHelper.diagnosticState()).append("\n\n");
        b.append("Scope: current process, developer account only; capture requires consent and resolved non-VIP.\n");
        b.append("Use official Yandex panel for actual SDK/adapter integration and its exported logs.\n");
        b.append("App callbacks cannot reveal all bidders, server routing or per-network no-fill.\n");
        b.append("Impressions count callbacks, not server billing. SDK automatic banner refresh may not have a corresponding app request.\n");
        b.append("No extra requests, device IDs, user IDs, URLs or raw impression payloads collected here.\n\n");
        b.append("CALLBACK / REQUEST COUNTS\n");
        for (Map.Entry<String,Integer> e : COUNTS.entrySet()) b.append(e.getKey()).append(": ").append(e.getValue()).append('\n');
        if (COUNTS.isEmpty()) b.append("No captured events.\n");
        b.append("\nOBSERVED IMPRESSIONS BY NETWORK AND FORMAT\n");
        for (Map.Entry<String,Integer> e : IMPRESSIONS.entrySet()) b.append(e.getKey()).append(": ").append(e.getValue()).append('\n');
        if (IMPRESSIONS.isEmpty()) b.append("None captured; not evidence of failed integration.\n");
        b.append("\nEVENT LOG (latest ").append(LIMIT).append(", total ").append(sequence).append(")\n");
        for (String e : EVENTS) b.append(e).append('\n');
        return b.toString();
    }
    private static boolean valid(Activity a) { return a != null && !a.isFinishing() && !a.isDestroyed() && isDeveloper(); }
    private static Button button(Context context, String label) {
        Button b = new Button(context); b.setText(label); b.setTextColor(Color.BLACK); return b;
    }
    static void show(Activity a) {
        if (!valid(a)) return;
        boolean en = "en".equals(a.getSharedPreferences("app_prefs", Context.MODE_PRIVATE).getString("app_language", "ar"));
        android.view.ContextThemeWrapper light = new android.view.ContextThemeWrapper(a, android.R.style.Theme_Material_Light_Dialog_Alert);
        LinearLayout body = new LinearLayout(light); body.setOrientation(LinearLayout.VERTICAL); body.setBackgroundColor(Color.WHITE);
        ScrollView scroll = new ScrollView(light); scroll.setBackgroundColor(Color.WHITE);
        TextView text = new TextView(light); text.setTextColor(Color.BLACK); text.setTextSize(12f);
        text.setTypeface(Typeface.MONOSPACE); text.setTextIsSelectable(true); text.setTextDirection(View.TEXT_DIRECTION_LTR);
        int pad = Math.round(12*a.getResources().getDisplayMetrics().density); text.setPadding(pad,pad,pad,pad);
        text.setText(snapshot(a)); scroll.addView(text); body.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        Button refresh = button(light,en?"Refresh report":"تحديث التقرير");
        LinearLayout actions = new LinearLayout(light);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.addView(refresh,new LinearLayout.LayoutParams(0,-2,1));
        Button share = button(light,en?"Share report":"مشاركة التقرير");
        actions.addView(share,new LinearLayout.LayoutParams(0,-2,1));
        body.addView(actions,new LinearLayout.LayoutParams(-1,-2));
        AlertDialog dialog = new AlertDialog.Builder(light)
                .setTitle(en?"Ad diagnostics (developer)":"تشخيص الإعلانات (المطور)")
                .setView(body).setPositiveButton(en?"Copy":"نسخ",null)
                .setNeutralButton(en?"Yandex panel":"لوحة ياندكس",null)
                .setNegativeButton(en?"Close":"إغلاق",null).create();
        refresh.setOnClickListener(v -> { if(valid(a)) text.setText(snapshot(a)); else dialog.dismiss(); });
        share.setOnClickListener(v -> {
            if (!valid(a)) { dialog.dismiss(); return; }
            String report = snapshot(a);
            text.setText(report);
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_SUBJECT,"Setat ad diagnostics");
            intent.putExtra(Intent.EXTRA_TEXT,report);
            try { a.startActivity(Intent.createChooser(intent,en?"Share report":"مشاركة التقرير")); }
            catch (RuntimeException e) { Toast.makeText(a,en?"Unable to share; use Copy":"تعذرت المشاركة؛ استخدم نسخ",Toast.LENGTH_SHORT).show(); }
        });
        dialog.show();
        if (dialog.getWindow()!=null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.WHITE));
            dialog.getWindow().setLayout(-1,Math.round(a.getResources().getDisplayMetrics().heightPixels*0.82f));
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(Color.BLACK);
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(Color.BLACK);
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(Color.BLACK);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (!valid(a)) { dialog.dismiss(); return; }
            ClipboardManager cb = (ClipboardManager)a.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cb != null) { String report=snapshot(a); text.setText(report); cb.setPrimaryClip(ClipData.newPlainText("Setat ad diagnostics",report));
                Toast.makeText(a,en?"Copied":"تم النسخ",Toast.LENGTH_SHORT).show(); }
        });
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            if (!valid(a)) { dialog.dismiss(); return; }
            if (!canCapture(a) || !YandexAdsHelper.isInitialized()) {
                Toast.makeText(a,en?"SDK not initialized or ads blocked by consent/VIP":"التهيئة غير مكتملة أو الإعلانات محجوبة بسبب الموافقة أو VIP",Toast.LENGTH_LONG).show(); return;
            }
            dialog.dismiss();
            try { YandexAds.showDebugPanel(a); }
            catch (RuntimeException | LinkageError e) { Toast.makeText(a,en?"Yandex panel unavailable":"تعذر فتح لوحة ياندكس",Toast.LENGTH_SHORT).show(); }
        });
    }
}
