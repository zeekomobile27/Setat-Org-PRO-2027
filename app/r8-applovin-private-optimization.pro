# Experimental narrow patch: build 175, AppLovin SDK 13.6.4 only.
# Replays the AppLovin consumer rules from the merged configuration.
# Re-audit before changing SDK version. All other libraries' rules remain active.
# No allowshrinking or allowobfuscation is introduced.

# Add project specific ProGuard rules here.

# By default, the flags in this file are appended to flags specified
# in /Users/username/Library/Android/sdk/tools/proguard/proguard-android.txt
# You can edit the include path and order by changing the proguardFiles
# directive in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# Add any project specific keep options here:

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}


# Do not warn about unknown referenced methods if compiling against older Android versions or Google Play Services Identifier APIs without reflection
-dontwarn com.applovin.**
-dontwarn androidx.lifecycle.*
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,Exceptions,*Annotation*
# Keep public SDK surface and all packages outside implementation namespace unchanged.
-keep class !com.applovin.impl.**,com.applovin.** { *; }
# Keep implementation class names, fields, non-private methods, constructors,
# and native methods. Do not relax shrinking or obfuscation.
-keep class com.applovin.impl.** {
    <fields>;
    !private <methods>;
    <init>(...);
    native <methods>;
}
# Only private non-native methods may be optimized. Other keep rules still apply.
-keepclassmembers,allowoptimization class com.applovin.impl.** {
    private !native <methods>;
}
-keep class com.iab.omid.library.applovin.** { *; }
-keep class com.google.android.gms.ads.identifier.** { *; }
-keep class com.google.android.gms.appset.** { *; }
-keep class com.google.android.gms.tasks.** { *; }
-keep public class com.google.android.ump.** { public protected *; }
