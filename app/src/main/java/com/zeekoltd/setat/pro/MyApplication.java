package com.zeekoltd.setat.pro;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Bundle;
import com.google.firebase.analytics.FirebaseAnalytics;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

// Firebase and Yandex AppMetrica SDK imports
import com.google.firebase.FirebaseApp;
import io.appmetrica.analytics.AppMetrica;
import io.appmetrica.analytics.AppMetricaConfig;

public class MyApplication extends Application {

    private boolean metricaStarted;

    private void updatePrivacyCollection() {
        // Analytics follows the accepted privacy policy, independently of age data.
        boolean consented = getSharedPreferences("app_prefs", MODE_PRIVATE)
                .getBoolean("privacy_accepted", false);
        FirebaseAnalytics.getInstance(this).setAnalyticsCollectionEnabled(consented);
        if (consented && !metricaStarted) {
            AppMetricaConfig config = AppMetricaConfig.newConfigBuilder(
                    "5454e1a6-df0d-4d74-baa4-34d0c1fcb221").build();
            AppMetrica.activate(getApplicationContext(), config);
            AppMetrica.enableActivityAutoTracking(this);
            metricaStarted = true;
        }
        if (metricaStarted) AppMetrica.setDataSendingEnabled(consented);
    }

    private boolean isOwnActivity(Activity activity) {
        return activity.getClass().getName().startsWith(getPackageName() + ".");
    }

    @Override
    protected void attachBaseContext(Context base) {
        // 🌟 فرض حجم الخط الثابت (1.0) لحماية التصميم 🌟
        super.attachBaseContext(updateResources(base));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        
        updateResources(this);

        FirebaseApp.initializeApp(this);
        SubscriptionManager.getInstance().initialize(this);

        // One-time cleanup of the obsolete local age-screen category from older builds.
        android.content.SharedPreferences appPrefs = getSharedPreferences("app_prefs", MODE_PRIVATE);
        if (!appPrefs.getBoolean("legacy_age_category_cleared_v1", false)) {
            getSharedPreferences("local_age_screen_v1", MODE_PRIVATE).edit().clear().apply();
            appPrefs.edit().putBoolean("legacy_age_category_cleared_v1", true).apply();
        }
        updatePrivacyCollection();

        // مراقب دورة حياة الشاشات
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {
                updateResources(activity); // ضمان تطبيق الخط فور إنشاء أي شاشة
            }
            @Override public void onActivityStarted(@NonNull Activity activity) { }
            @Override public void onActivityResumed(@NonNull Activity activity) {
                if (isOwnActivity(activity)) updatePrivacyCollection();
            }
            @Override public void onActivityPaused(@NonNull Activity activity) { }
            @Override public void onActivityStopped(@NonNull Activity activity) { }
            @Override public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {}
            @Override public void onActivityDestroyed(@NonNull Activity activity) {}
        });
    }

    // دالة تحديث الموارد وفرض مقياس الخط
    private Context updateResources(Context context) {
        Configuration configuration = context.getResources().getConfiguration();
        if (configuration.fontScale != 1.0f) {
            configuration.fontScale = 1.0f;
            return context.createConfigurationContext(configuration);
        }
        return context;
    }
}
