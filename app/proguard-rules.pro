# apk-parser is only used for resources.arsc and binary XML; its optional certificate support is absent.
-dontwarn org.bouncycastle.**
-dontwarn javax.annotation.**

# libxposed API 102 is compileOnly (provided by LSPosed / Vector inside host processes).
-dontwarn io.github.libxposed.annotation.**
# FingerprintManager left the public SDK in android-37 (compileSdk); it still exists on Android 16 devices
# (LockArrange checks enrolled prints through it).
-dontwarn android.hardware.fingerprint.FingerprintManager
-adaptresourcefilecontents META-INF/xposed/java_init.list
# The entry class named in META-INF/xposed/java_init.list (kept unobfuscated so logs stay readable).
-keep public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}
-keep class dev.nebula.glass.hook.** { *; }
