# Keep stack traces readable; these attributes do not keep whole app classes.
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,EnclosingMethod,InnerClasses

# JNI exports use the exact class and native method names in AudioEngine.cpp.
# Keep those names only; Java helper members remain eligible for R8.
-keep class com.zeekoltd.setat.pro.NativeAudioEngine {
    native <methods>;
}

# Firebase Realtime Database uses these DTOs via getValue(Model.class).
# Preserve only their no-argument constructors and public field names. This
# pattern covers every screen-specific SetModelV2; the earlier exact rule only
# protected FavoritesActivity's copy, leaving other download_url fields renameable.
-keepclassmembers,allowoptimization class com.zeekoltd.setat.pro.**$SetModelV2 {
    public <init>();
    public <fields>;
}

-keepclassmembers,allowoptimization class com.zeekoltd.setat.pro.**$SetModelSearch {
    public <init>();
    public <fields>;
}

-keepclassmembers,allowoptimization class com.zeekoltd.setat.pro.**$ThemeModel {
    public <init>();
    public <fields>;
}

-keepclassmembers,allowoptimization class com.zeekoltd.setat.pro.**$SupportChatMessage {
    public <init>();
    public <fields>;
}

# This Firebase DTO is used for exclusive-set records.
-keepclassmembers,allowoptimization class com.zeekoltd.setat.pro.**$ExclusiveSet {
    public <init>();
    public <fields>;
}

# Layout XML names this custom view; app code also reflects on these three methods.
-keepnames class com.zeekoltd.setat.pro.MovingBorderView
-keepclassmembers,allowoptimization class com.zeekoltd.setat.pro.MovingBorderView {
    public <init>(android.content.Context, android.util.AttributeSet);
    public void setCornerRadius(float);
    public void setGlowColor(java.lang.String);
    public void setContinuousMode(boolean);
}

# Optional Pangle types reported missing by R8; these suppress warnings only.
-dontwarn com.bytedance.sdk.openadsdk.core.model.NetExtParams$RenderType
-dontwarn com.bytedance.sdk.openadsdk.core.settings.TTSdkSettings$FETCH_REQUEST_SOURCE

# Mintegral's official adapter AAR supplies its own consumer rules, including
# the narrow AndroidX compatibility keeps it requires. Do not duplicate those
# app-level rules here; retain dependency-provided consumer rules as merged by R8.

# Keep the merged rule export used by CI for diagnosis.
-printconfiguration build/outputs/mapping/release/r8-merged-configuration.txt

# RevenueCat's dependency contributes the SDK-specific consumer rules shown in
# the merged configuration (enum names, Parcelable creators, and serialization).
# Avoid an app-level keep-all rule so R8 can shrink and obfuscate unused SDK code.

# BIGO 6.2.0.0: exact adapter entry points verified in the release DEX.
# Other adapter entry points and SDK internals are protected by the merged
# dependency consumer rules. Do not keep the entire mediation namespace.
-keep class com.yandex.mobile.ads.mediation.appopen.BigoAdsAppOpenAdAdapter { *; }
-keep class com.yandex.mobile.ads.mediation.banner.BigoAdsBannerAdapter { *; }
-keep class com.yandex.mobile.ads.mediation.interstitial.BigoAdsInterstitialAdapter { *; }
-keep class com.yandex.mobile.ads.mediation.nativeads.BigoAdsNativeAdapter { *; }
-keep class com.yandex.mobile.ads.mediation.rewarded.BigoAdsRewardedAdapter { *; }
