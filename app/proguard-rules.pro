# apk-parser is only used for resources.arsc and binary XML; its optional certificate support is absent.
-dontwarn org.bouncycastle.**
-dontwarn javax.annotation.**

# Xposed API is compileOnly (provided by Vector/LSPosed inside host processes).
-dontwarn de.robv.android.xposed.**
# android.app.AndroidAppHelper is in the same Xposed API jar (used by SystemUiPanels' screen capture).
-dontwarn android.app.AndroidAppHelper

# Preserve all Xposed hook entry points listed in assets/xposed_init and hook classes.
-keep class * implements de.robv.android.xposed.IXposedHookLoadPackage {
    public <init>();
    public void handleLoadPackage(de.robv.android.xposed.callbacks.XC_LoadPackage$LoadPackageParam);
}
-keep class * implements de.robv.android.xposed.IXposedHookZygoteInit {
    public <init>();
    public void initZygote(de.robv.android.xposed.IXposedHookZygoteInit$StartupParam);
}
-keep class dev.nebula.glass.hook.** { *; }
