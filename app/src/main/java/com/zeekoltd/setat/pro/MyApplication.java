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
    private boolean foregroundCheckNeeded = true;
    private int startedAppActivities;

    private void updateAgePrivacy() {
        boolean allowed = AgeProtectionManager.allowsCommercialFeatures();
        FirebaseAnalytics.getInstance(this).setAnalyticsCollectionEnabled(allowed);
        if (allowed && !metricaStarted) {
            AppMetricaConfig config = AppMetricaConfig.newConfigBuilder(
                    "5454e1a6-df0d-4d74-baa4-34d0c1fcb221").build();
            AppMetrica.activate(getApplicationContext(), config);
            AppMetrica.enableActivityAutoTracking(this);
            metricaStarted = true;
        }
        if (metricaStarted) AppMetrica.setDataSendingEnabled(allowed);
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

        updateAgePrivacy();
        AgeProtectionManager.addListener(this::updateAgePrivacy);

        // مراقب دورة حياة الشاشات
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {
                updateResources(activity); // ضمان تطبيق الخط فور إنشاء أي شاشة
            }
            @Override public void onActivityResumed(@NonNull Activity activity) {
                if (isOwnActivity(activity) && !(activity instanceof SplashsctivityActivity)) {
                    boolean foregroundEntry = foregroundCheckNeeded;
                    foregroundCheckNeeded = false;
                    AgeProtectionManager.onActivityResumed(activity, foregroundEntry);
                }
            }
            @Override public void onActivityStarted(@NonNull Activity activity) {
                if (isOwnActivity(activity)) startedAppActivities++;
            }
            @Override public void onActivityPaused(@NonNull Activity activity) {
                AgeProtectionManager.onActivityPaused(activity);
            }
            @Override public void onActivityStopped(@NonNull Activity activity) {
                if (isOwnActivity(activity) && --startedAppActivities <= 0) {
                    startedAppActivities = 0;
                    foregroundCheckNeeded = true;
                }
            }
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
