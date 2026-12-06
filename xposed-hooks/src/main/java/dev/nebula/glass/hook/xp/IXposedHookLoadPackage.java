package dev.nebula.glass.hook.xp;

/** A hook group started by {@link NebulaModule} for every package loaded into a scoped process. */
public interface IXposedHookLoadPackage {
    void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable;
}
