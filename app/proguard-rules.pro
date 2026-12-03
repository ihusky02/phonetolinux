# Add project specific ProGuard rules here.
# By default, the flags in this file are appended to flags specified
# in getDefaultProguardFile('proguard-android-optimize.txt').

# NanoHTTPD rules (actual package is fi.iki.elonen)
-keep class fi.iki.elonen.** { *; }
-keep class org.nanohttpd.** { *; }

# Gson rules & DTO payloads
-keepattributes Signature
-keepattributes *Annotation*
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-keep class pl.stanislawtlolka.phonetolinux.data.** { *; }
-keep class pl.stanislawtlolka.phonetolinux.endpoints.DeviceInfoPayload { *; }
-keep class pl.stanislawtlolka.phonetolinux.utils.FileModel { *; }

# Retrofit rules
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations
-dontwarn retrofit2.**
