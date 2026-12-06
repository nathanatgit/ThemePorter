package dev.nebula.glass.hook.xp;

import android.content.pm.ApplicationInfo;

/** Holder for {@link LoadPackageParam}, named like the legacy API so the hook groups keep their signatures. */
public final class XC_LoadPackage {
    private XC_LoadPackage() {
    }

    /** The package whose classloader is ready (libxposed {@code onPackageReady}). */
    public static final class LoadPackageParam {
        public final String packageName;
        public final String processName;
        public final ClassLoader classLoader;
        public final ApplicationInfo appInfo;
        public final boolean isFirstApplication;

        public LoadPackageParam(String packageName, String processName, ClassLoader classLoader,
                         ApplicationInfo appInfo, boolean isFirstApplication) {
            this.packageName = packageName;
            this.processName = processName;
            this.classLoader = classLoader;
            this.appInfo = appInfo;
            this.isFirstApplication = isFirstApplication;
        }
    }
}
