package dev.nebula.glass.hook.xp;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The reflection helpers the hooks used from the legacy XposedHelpers, re-implemented on plain reflection
 * (libxposed has none). Same lookup rules: fields and best-match methods search the class hierarchy, exact
 * methods only the class itself; failures throw {@link NoSuchFieldError} / {@link NoSuchMethodError}.
 */
public final class XposedHelpers {
    private XposedHelpers() {
    }

    private static final Object MISSING = new Object();
    private static final ConcurrentHashMap<String, Object> fieldCache = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Object> methodCache = new ConcurrentHashMap<>();

    /** Thrown by {@link #findClass} when the class is missing. */
    public static final class ClassNotFoundError extends Error {
        public ClassNotFoundError(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Wraps an exception thrown by a method invoked through {@link #callMethod}. */
    public static final class InvocationTargetError extends Error {
        public InvocationTargetError(Throwable cause) {
            super(cause);
        }
    }

    // ---- classes ----

    public static Class<?> findClass(String className, ClassLoader classLoader) {
        try {
            return Class.forName(className, false, classLoader == null ? XposedHelpers.class.getClassLoader() : classLoader);
        } catch (ClassNotFoundException e) {
            throw new ClassNotFoundError(className, e);
        }
    }

    public static Class<?> findClassIfExists(String className, ClassLoader classLoader) {
        try {
            return findClass(className, classLoader);
        } catch (ClassNotFoundError e) {
            return null;
        }
    }

    // ---- fields ----

    public static Field findField(Class<?> clazz, String fieldName) {
        String key = clazz.getName() + '#' + fieldName + '@' + System.identityHashCode(clazz);
        Object cached = fieldCache.get(key);
        if (cached == MISSING) throw new NoSuchFieldError(key);
        if (cached != null) return (Field) cached;
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                fieldCache.put(key, f);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        fieldCache.put(key, MISSING);
        throw new NoSuchFieldError(key);
    }

    public static Field findFieldIfExists(Class<?> clazz, String fieldName) {
        try {
            return findField(clazz, fieldName);
        } catch (NoSuchFieldError e) {
            return null;
        }
    }

    public static Object getObjectField(Object obj, String fieldName) {
        try {
            return findField(obj.getClass(), fieldName).get(obj);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        }
    }

    public static void setObjectField(Object obj, String fieldName, Object value) {
        try {
            findField(obj.getClass(), fieldName).set(obj, value);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        }
    }

    public static int getIntField(Object obj, String fieldName) {
        try {
            return findField(obj.getClass(), fieldName).getInt(obj);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        }
    }

    public static void setIntField(Object obj, String fieldName, int value) {
        try {
            findField(obj.getClass(), fieldName).setInt(obj, value);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        }
    }

    public static float getFloatField(Object obj, String fieldName) {
        try {
            return findField(obj.getClass(), fieldName).getFloat(obj);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        }
    }

    public static void setFloatField(Object obj, String fieldName, float value) {
        try {
            findField(obj.getClass(), fieldName).setFloat(obj, value);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        }
    }

    public static boolean getBooleanField(Object obj, String fieldName) {
        try {
            return findField(obj.getClass(), fieldName).getBoolean(obj);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        }
    }

    public static void setBooleanField(Object obj, String fieldName, boolean value) {
        try {
            findField(obj.getClass(), fieldName).setBoolean(obj, value);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        }
    }

    // ---- methods ----

    /** Method declared by [clazz] itself with exactly these parameter types (Class or class-name Strings). */
    public static Method findMethodExact(Class<?> clazz, String methodName, Object... parameterTypes) {
        Class<?>[] types = toClasses(clazz.getClassLoader(), parameterTypes);
        String key = clazz.getName() + '#' + methodName + Arrays.toString(types) + "#exact@" + System.identityHashCode(clazz);
        Object cached = methodCache.get(key);
        if (cached == MISSING) throw new NoSuchMethodError(key);
        if (cached != null) return (Method) cached;
        try {
            Method m = clazz.getDeclaredMethod(methodName, types);
            m.setAccessible(true);
            methodCache.put(key, m);
            return m;
        } catch (NoSuchMethodException e) {
            methodCache.put(key, MISSING);
            throw new NoSuchMethodError(key);
        }
    }

    public static Method findMethodExactIfExists(Class<?> clazz, String methodName, Object... parameterTypes) {
        try {
            return findMethodExact(clazz, methodName, parameterTypes);
        } catch (NoSuchMethodError | ClassNotFoundError e) {
            return null;
        }
    }

    public static Method findMethodExactIfExists(String className, ClassLoader classLoader, String methodName, Object... parameterTypes) {
        Class<?> c = findClassIfExists(className, classLoader);
        return c == null ? null : findMethodExactIfExists(c, methodName, parameterTypes);
    }

    /**
     * Hooks [methodName] declared by [clazz]. The last vararg is the callback; the others are the parameter types
     * (Class objects or class names).
     */
    public static XC_MethodHook.Unhook findAndHookMethod(Class<?> clazz, String methodName, Object... parameterTypesAndCallback) {
        if (parameterTypesAndCallback.length == 0
                || !(parameterTypesAndCallback[parameterTypesAndCallback.length - 1] instanceof XC_MethodHook)) {
            throw new IllegalArgumentException("no callback defined");
        }
        XC_MethodHook callback = (XC_MethodHook) parameterTypesAndCallback[parameterTypesAndCallback.length - 1];
        Object[] types = Arrays.copyOf(parameterTypesAndCallback, parameterTypesAndCallback.length - 1);
        return XposedBridge.hookMethod(findMethodExact(clazz, methodName, types), callback);
    }

    public static XC_MethodHook.Unhook findAndHookMethod(String className, ClassLoader classLoader, String methodName, Object... parameterTypesAndCallback) {
        return findAndHookMethod(findClass(className, classLoader), methodName, parameterTypesAndCallback);
    }

    /** The most specific method named [methodName] in [clazz] or its superclasses that accepts [args]. */
    public static Method findMethodBestMatch(Class<?> clazz, String methodName, Object... args) {
        Class<?>[] argTypes = new Class<?>[args.length];
        for (int i = 0; i < args.length; i++) argTypes[i] = args[i] == null ? null : args[i].getClass();
        String key = clazz.getName() + '#' + methodName + Arrays.toString(argTypes) + "#best@" + System.identityHashCode(clazz);
        Object cached = methodCache.get(key);
        if (cached == MISSING) throw new NoSuchMethodError(key);
        if (cached != null) return (Method) cached;
        Method best = null;
        int bestCost = Integer.MAX_VALUE;
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(methodName)) continue;
                Class<?>[] params = m.getParameterTypes();
                if (params.length != argTypes.length) continue;
                int cost = cost(argTypes, params);
                if (cost < bestCost) {
                    best = m;
                    bestCost = cost;
                }
            }
        }
        if (best == null) {
            methodCache.put(key, MISSING);
            throw new NoSuchMethodError(key);
        }
        best.setAccessible(true);
        methodCache.put(key, best);
        return best;
    }

    public static Object callMethod(Object obj, String methodName, Object... args) {
        try {
            return findMethodBestMatch(obj.getClass(), methodName, args).invoke(obj, args);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        } catch (InvocationTargetException e) {
            throw new InvocationTargetError(e.getCause());
        }
    }

    public static Object callStaticMethod(Class<?> clazz, String methodName, Object... args) {
        try {
            Method m = findMethodBestMatch(clazz, methodName, args);
            if (!Modifier.isStatic(m.getModifiers())) throw new NoSuchMethodError(clazz.getName() + '#' + methodName + " is not static");
            return m.invoke(null, args);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        } catch (InvocationTargetException e) {
            throw new InvocationTargetError(e.getCause());
        }
    }

    // ---- matching ----

    private static Class<?>[] toClasses(ClassLoader loader, Object[] types) {
        Class<?>[] out = new Class<?>[types.length];
        for (int i = 0; i < types.length; i++) {
            Object t = types[i];
            if (t instanceof Class) out[i] = (Class<?>) t;
            else if (t instanceof String) out[i] = findClass((String) t, loader);
            else throw new IllegalArgumentException("parameter type must be Class or String: " + t);
        }
        return out;
    }

    /** Lower is closer; MAX_VALUE when [args] cannot be passed to [params]. */
    private static int cost(Class<?>[] args, Class<?>[] params) {
        int total = 0;
        for (int i = 0; i < args.length; i++) {
            int c = cost(args[i], params[i]);
            if (c == Integer.MAX_VALUE) return Integer.MAX_VALUE;
            total += c;
        }
        return total;
    }

    private static int cost(Class<?> arg, Class<?> param) {
        if (arg == null) return param.isPrimitive() ? Integer.MAX_VALUE : 1;
        if (param.isPrimitive()) {
            Class<?> prim = unbox(arg);
            if (prim == null) return Integer.MAX_VALUE;
            if (prim == param) return 0;
            int from = WIDENING.indexOf(prim.getName()), to = WIDENING.indexOf(param.getName());
            if (prim == char.class) from = WIDENING.indexOf("short"); // char widens like short (to int and up)
            return from >= 0 && to > from && param != char.class ? 10 + (to - from) : Integer.MAX_VALUE;
        }
        if (param == arg) return 0;
        if (!param.isAssignableFrom(arg)) return Integer.MAX_VALUE;
        int depth = 1;
        for (Class<?> c = arg.getSuperclass(); c != null && param.isAssignableFrom(c); c = c.getSuperclass()) depth++;
        return depth;
    }

    private static final java.util.List<String> WIDENING = Arrays.asList("byte", "short", "int", "long", "float", "double");

    private static Class<?> unbox(Class<?> c) {
        if (c == Integer.class) return int.class;
        if (c == Float.class) return float.class;
        if (c == Boolean.class) return boolean.class;
        if (c == Long.class) return long.class;
        if (c == Double.class) return double.class;
        if (c == Short.class) return short.class;
        if (c == Byte.class) return byte.class;
        if (c == Character.class) return char.class;
        return null;
    }
}
