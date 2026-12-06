package dev.nebula.glass.hook.xp;

import java.lang.reflect.Member;
import java.util.HashMap;

/**
 * Before / after method callback with the legacy XposedBridge shape, run by {@link XposedBridge} through a
 * libxposed API 102 interceptor. The hooks were written against API 82; keeping this shape lets them move to the
 * modern framework without rewriting every callback.
 */
public abstract class XC_MethodHook {
    public final int priority;

    public XC_MethodHook() {
        this(XposedBridge.PRIORITY_DEFAULT);
    }

    public XC_MethodHook(int priority) {
        this.priority = priority;
    }

    /** Runs before the original. Setting a result or throwable here skips the original (and later interceptors). */
    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
    }

    /** Runs after the original; may replace the result or throwable. */
    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
    }

    /** One call of a hooked method. Field names match the legacy API. */
    public static final class MethodHookParam {
        public Member method;
        public Object thisObject;
        public Object[] args;

        private Object result;
        private Throwable throwable;
        boolean returnEarly;
        private HashMap<String, Object> extra;

        MethodHookParam(Member method, Object thisObject, Object[] args) {
            this.method = method;
            this.thisObject = thisObject;
            this.args = args;
        }

        public Object getResult() {
            return result;
        }

        public void setResult(Object result) {
            this.result = result;
            this.throwable = null;
            this.returnEarly = true;
        }

        public Throwable getThrowable() {
            return throwable;
        }

        public boolean hasThrowable() {
            return throwable != null;
        }

        public void setThrowable(Throwable throwable) {
            this.throwable = throwable;
            this.result = null;
            this.returnEarly = true;
        }

        public Object getResultOrThrowable() throws Throwable {
            if (throwable != null) throw throwable;
            return result;
        }

        /** Per-call scratch value, shared between the before and after callback of this call. */
        public Object getObjectExtra(String key) {
            return extra == null ? null : extra.get(key);
        }

        public void setObjectExtra(String key, Object o) {
            if (extra == null) extra = new HashMap<>();
            extra.put(key, o);
        }
    }

    /** Handle for removing one installed hook. */
    public final class Unhook {
        private final Member hookMethod;
        private final io.github.libxposed.api.XposedInterface.HookHandle handle;

        Unhook(Member hookMethod, io.github.libxposed.api.XposedInterface.HookHandle handle) {
            this.hookMethod = hookMethod;
            this.handle = handle;
        }

        public Member getHookedMethod() {
            return hookMethod;
        }

        public XC_MethodHook getCallback() {
            return XC_MethodHook.this;
        }

        public void unhook() {
            handle.unhook();
        }
    }
}
