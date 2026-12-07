-dontwarn org.bouncycastle.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn com.sun.jna.**
-dontwarn java.awt.*
# JNA resolves interface methods and native dispatch symbols by their original names.
-keep class com.sun.jna.* { *; }
-keep class * extends com.sun.jna.* { *; }
-keepclassmembers class * extends com.sun.jna.* { public *; }
-keep interface ai.openclaw.app.gateway.CloudflareSodiumLibrary { *; }
-dontwarn javax.naming.**
-dontwarn lombok.Generated
-dontwarn org.slf4j.impl.StaticLoggerBinder
-dontwarn sun.net.spi.nameservice.NameServiceDescriptor

# Release builds drop verbose/debug logging; warnings and errors stay for field diagnosis.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
