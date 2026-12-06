package dev.nebula.glass.hook.xp;

import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;

/**
 * Legacy-shaped hook installer on top of the libxposed API 102 framework handed to {@link NebulaModule}.
 * Callback exceptions are caught and logged and the call continues as if the callback had not run, like API 82.
 */
public final class XposedBridge {
    public static final int PRIORITY_DEFAULT = XposedInterface.PRIORITY_DEFAULT;
    private static final String TAG = "NebulaGlass";

    private static volatile XposedInterface framework;

    private XposedBridge() {
    }

    public static void attach(XposedInterface f) {
        framework = f;
    }

    /** The libxposed framework for this process. Throws before {@link NebulaModule} is loaded. */
    public static XposedInterface framework() {
        XposedInterface f = framework;
        if (f == null) throw new IllegalStateException("Xposed framework not attached");
        return f;
    }

    public static XC_MethodHook.Unhook hookMethod(Member hookMethod, XC_MethodHook callback) {
        if (!(hookMethod instanceof Method) && !(hookMethod instanceof Constructor)) {
            throw new IllegalArgumentException("Only methods and constructors can be hooked: " + hookMethod);
        }
        if (Modifier.isAbstract(hookMethod.getModifiers())) {
            throw new IllegalArgumentException("Cannot hook abstract methods: " + hookMethod);
        }
        final Member member = hookMethod;
        XposedInterface.HookHandle handle = framework().hook((Executable) hookMethod)
                .setPriority(callback.priority)
                .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                .intercept(chain -> intercept(member, callback, chain));
        return callback.new Unhook(hookMethod, handle);
    }

    private static Object intercept(Member member, XC_MethodHook callback, XposedInterface.Chain chain) throws Throwable {
        List<Object> list = chain.getArgs();
        XC_MethodHook.MethodHookParam p = new XC_MethodHook.MethodHookParam(member, chain.getThisObject(), list.toArray());
        try {
            callback.beforeHookedMethod(p);
        } catch (Throwable t) {
            Log.e(TAG, "beforeHookedMethod failed in " + member, t);
            p.setResult(null);
            p.returnEarly = false;
        }
        if (!p.returnEarly) {
            try {
                p.setResult(chain.proceed(p.args));
            } catch (Throwable t) {
                p.setThrowable(t);
            }
        }
        Object lastResult = p.getResult();
        Throwable lastThrowable = p.getThrowable();
        try {
            callback.afterHookedMethod(p);
        } catch (Throwable t) {
            Log.e(TAG, "afterHookedMethod failed in " + member, t);
            if (lastThrowable == null) p.setResult(lastResult);
            else p.setThrowable(lastThrowable);
        }
        return p.getResultOrThrowable();
    }

    public static Set<XC_MethodHook.Unhook> hookAllMethods(Class<?> hookClass, String methodName, XC_MethodHook callback) {
        Set<XC_MethodHook.Unhook> unhooks = new HashSet<>();
        for (Method m : hookClass.getDeclaredMethods()) {
            if (m.getName().equals(methodName) && !Modifier.isAbstract(m.getModifiers())) {
                unhooks.add(hookMethod(m, callback));
            }
        }
        return unhooks;
    }

    public static Set<XC_MethodHook.Unhook> hookAllConstructors(Class<?> hookClass, XC_MethodHook callback) {
        Set<XC_MethodHook.Unhook> unhooks = new HashSet<>();
        for (Constructor<?> c : hookClass.getDeclaredConstructors()) unhooks.add(hookMethod(c, callback));
        return unhooks;
    }

    /** Calls the original method, bypassing every hook. Throws {@link InvocationTargetException} like reflection. */
    public static Object invokeOriginalMethod(Member method, Object thisObject, Object[] args)
            throws IllegalAccessException, IllegalArgumentException, InvocationTargetException {
        if (args == null) args = new Object[0];
        if (method instanceof Method) {
            return framework().getInvoker((Method) method)
                    .setType(XposedInterface.Invoker.Type.ORIGIN)
                    .invoke(thisObject, args);
        }
        if (method instanceof Constructor) {
            return framework().getInvoker((Constructor<?>) method)
                    .setType(XposedInterface.Invoker.Type.ORIGIN)
                    .invoke(thisObject, args);
        }
        throw new IllegalArgumentException("method must be of type Method or Constructor");
    }

    public static void log(String text) {
        Log.i(TAG, text);
    }

    public static void log(Throwable t) {
        Log.e(TAG, Log.getStackTraceString(t));
    }
}
