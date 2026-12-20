package dev.smoothzoom.zt;

import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.animation.AccelerateDecelerateInterpolator;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * 0.5: initialize with the final package classloader and retime native animators.
 * Scoped to the main com.android.camera process and exact animator identity.
 * No F0 hook, camera request replay, lens selection, zoom cap, or HAL modification.
 */
public final class ZoomHook extends XposedModule {
    private static final String TAG = "SmoothZoom17T";
    private static final String CAMERA = "com.android.camera";
    private static final String GROUP = "settings";
    private static final int MAX_TRACE = 400;

    private final ThreadLocal<Active> active = new ThreadLocal<>();
    private final ThreadLocal<Boolean> internal = new ThreadLocal<>();
    private final AtomicInteger traceCount = new AtomicInteger();
    private SharedPreferences prefs;
    private String process = "";
    private boolean installed;
    private ExecutorService writer;
    private File traceFile;
    private final TimeInterpolator smooth = new AccelerateDecelerateInterpolator();

    /** The exact animator receiver, optionally accessed through a verified native accessor. */
    private static final class Target {
        final String name;
        final Field animator;
        final Method ownerAccessor;

        Target(String name, Field animator, Method ownerAccessor) {
            this.name = name;
            this.animator = animator;
            this.ownerAccessor = ownerAccessor;
        }

        boolean matches(Object owner, Object animation) throws Exception {
            Object actualOwner = ownerAccessor != null ? ownerAccessor.invoke(owner) : owner;
            return actualOwner != null && animator.get(actualOwner) == animation;
        }
    }

    /** A stack is needed because Wm.i.I may call Vm.e.a before starting its own animator. */
    private static final class Active {
        final Target target;
        final Object owner;
        final Active parent;
        Active(Target target, Object owner, Active parent) {
            this.target = target;
            this.owner = owner;
            this.parent = parent;
        }
    }

    @Override public void onModuleLoaded(ModuleLoadedParam param) {
        process = param.getProcessName();
        // No hooks or private-file writes here: the application may not yet be ready.
        info("MODULE_LOADED v0.5-native-beta process=" + process + " pid=" + android.os.Process.myPid());
    }

    private boolean isMainCamera(PackageLoadedParam param) {
        if (!CAMERA.equals(param.getPackageName())) return false;
        ApplicationInfo app = param.getApplicationInfo();
        String expected = app.processName == null ? CAMERA : app.processName;
        return param.isFirstPackage() && expected.equals(process);
    }

    @Override public void onPackageLoaded(PackageLoadedParam param) {
        if (!CAMERA.equals(param.getPackageName())) return;
        info("PACKAGE_LOADED process=" + process + " first=" + param.isFirstPackage());
        if (isMainCamera(param)) initTrace(param.getApplicationInfo());
        if (traceFile != null) info("PACKAGE_LOADED main camera");
    }

    @Override public void onPackageReady(PackageReadyParam param) {
        if (!CAMERA.equals(param.getPackageName())) return;
        if (!isMainCamera(param)) {
            info("PACKAGE_READY skipped non-main process=" + process);
            return;
        }
        if (installed) return;
        installed = true;
        initTrace(param.getApplicationInfo());
        info("PACKAGE_READY v0.5-native-beta process=" + process + " pid=" + android.os.Process.myPid());
        ClassLoader loader = param.getClassLoader();

        try {
            prefs = getRemotePreferences(GROUP);
            info("SETTINGS enabled=" + enabled() + " duration=" + duration());
        } catch (Throwable t) {
            info("SETTINGS_UNAVAILABLE " + t.getClass().getSimpleName());
        }

        // Only starts of exact, statically checked camera animator fields inside the
        // corresponding zoom method can be modified. All other starts pass through.
        try {
            Method start = ValueAnimator.class.getDeclaredMethod("start");
            if (start.getReturnType() != void.class) throw new IllegalStateException("start signature");
            hook(start).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::onStart);
            info("NATIVE_START_READY");
        } catch (Throwable t) {
            info("NATIVE_START_UNAVAILABLE " + t.getClass().getSimpleName());
        }
        // Independent fallback if stock start calls are optimized/inlined.
        try {
            Method setter = ValueAnimator.class.getDeclaredMethod("setDuration", long.class);
            if (setter.getReturnType() != ValueAnimator.class) throw new IllegalStateException("duration signature");
            hook(setter).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::onDuration);
            info("NATIVE_DURATION_READY");
        } catch (Throwable t) {
            info("NATIVE_DURATION_UNAVAILABLE " + t.getClass().getSimpleName());
        }

        // Older zoom fragments, including continuous process variants.
        install(loader, "P4.J", "st", "m", null, null, float.class, float.class);
        install(loader, "P4.J", "tt", "n", null, null, float.class, int.class, boolean.class);
        install(loader, "P4.q", "at", "H", null, null, int.class, float.class, float.class);
        install(loader, "P4.q", "bt", "L", null, null, float.class, int.class);

        // Newer Camera 6.7 zoom implementation. I() can start e.b or e.c via y().
        // The inner a() owns b, whereas the outer I() owns c; matching identities
        // prevents applying the configuration twice to a nested start.
        try {
            Class<?> controller = Class.forName("Vm.e", false, loader);
            Class<?> cb = Class.forName("Lw.a", false, loader);
            install(loader, "Vm.e", "a", "b", null, null, float.class, float.class, cb);
            install(loader, "Wm.i", "I", "c", controller, "y", float.class, float.class);
        } catch (Throwable t) {
            info("NEWER_PATH_UNAVAILABLE " + t.getClass().getSimpleName());
        }
    }

    private void install(ClassLoader loader, String cls, String name, String field,
                         Class<?> indirectOwner, String accessorName, Class<?>... types) {
        final String label = cls + "." + name;
        try {
            Class<?> owner = Class.forName(cls, false, loader);
            Method method = owner.getDeclaredMethod(name, types);
            if (method.getReturnType() != void.class) throw new IllegalStateException("return type");
            Class<?> animatorOwner = indirectOwner != null ? indirectOwner : owner;
            Field animator = animatorOwner.getDeclaredField(field);
            if (!ValueAnimator.class.isAssignableFrom(animator.getType()))
                throw new IllegalStateException("animator type");
            animator.setAccessible(true);
            Method accessor = null;
            if (indirectOwner != null) {
                accessor = owner.getDeclaredMethod(accessorName);
                if (!indirectOwner.isAssignableFrom(accessor.getReturnType()))
                    throw new IllegalStateException("owner accessor type");
                accessor.setAccessible(true);
            }
            final Target target = new Target(label, animator, accessor);
            hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> inZoomMethod(chain, target));
            info("PATH_READY " + label + " field=" + field);
        } catch (Throwable t) {
            info("PATH_UNAVAILABLE " + label + " " + t.getClass().getSimpleName());
        }
    }

    private Object inZoomMethod(XposedInterface.Chain chain, Target target) throws Throwable {
        Object owner = chain.getThisObject();
        // No interception of camera worker threads, invalid receivers, or cross-app starts.
        if (owner == null || Looper.myLooper() != Looper.getMainLooper()) return chain.proceed();
        info("PATH_ENTER " + target.name);
        Active previous = active.get();
        active.set(new Active(target, owner, previous));
        try {
            return chain.proceed();
        } finally {
            if (previous == null) active.remove();
            else active.set(previous);
        }
    }

    private Active findTarget(Object receiver) {
        if (!(receiver instanceof ValueAnimator) || Looper.myLooper() != Looper.getMainLooper()) return null;
        for (Active a = active.get(); a != null; a = a.parent) {
            try {
                if (a.target.matches(a.owner, receiver)) return a;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private Object onDuration(XposedInterface.Chain chain) throws Throwable {
        if (Boolean.TRUE.equals(internal.get())) return chain.proceed();
        Active match = findTarget(chain.getThisObject());
        if (match == null) return chain.proceed();
        ValueAnimator animator = (ValueAnimator) chain.getThisObject();
        Object argument = chain.getArg(0);
        if (!(argument instanceof Long)) return chain.proceed();
        long stock = (Long) argument;
        if (!enabled() || stock <= 0 || stock > 2000 || animator.isRunning()) {
            info("DURATION_SKIP path=" + match.target.name + " stock=" + stock + " enabled=" + enabled());
            return chain.proceed();
        }
        long selected = duration();
        // One original setDuration call, preserving the stock call's return value.
        Object result = chain.proceed(new Object[]{selected});
        try {
            animator.setInterpolator(smooth);
        } catch (Throwable t) {
            info("INTERPOLATOR_UNAVAILABLE " + t.getClass().getSimpleName());
        }
        info("DURATION_APPLIED path=" + match.target.name + " stock=" + stock + " duration=" + selected);
        return result;
    }

    private Object onStart(XposedInterface.Chain chain) throws Throwable {
        Active match = findTarget(chain.getThisObject());
        if (match == null) return chain.proceed();
        ValueAnimator animator = (ValueAnimator) chain.getThisObject();

        // Native code can deliberately choose zero-duration transitions. Preserve those
        // as well as unusual timing and in-flight native animation changes.
        final String path = match.target.name;
        long stock = -1;
        TimeInterpolator original = null;
        boolean configurationStarted = false;
        try {
            stock = animator.getDuration();
            boolean on = enabled();
            if (!on || stock <= 0 || stock > 2000 || animator.isRunning()) {
                info("NATIVE_SKIP path=" + path + " stock=" + stock + " enabled=" + on);
            } else {
                int selected = duration();
                original = animator.getInterpolator();
                configurationStarted = true;
                internal.set(true);
                animator.setDuration(selected);
                animator.setInterpolator(smooth);
                info("NATIVE_APPLIED path=" + path + " stock=" + stock + " duration=" + selected);
            }
        } catch (Throwable t) {
            if (configurationStarted) {
                try { animator.setDuration(stock); animator.setInterpolator(original); }
                catch (Throwable ignored) {}
            }
            info("NATIVE_ERROR path=" + path + " " + t.getClass().getSimpleName());
        } finally {
            internal.remove();
        }

        // Always let the STOCK animator start exactly once. Its own listeners, endpoints,
        // lens switching, cancellation, and normal request pipeline are untouched.
        return chain.proceed();
    }

    private boolean enabled() {
        try { return prefs != null && prefs.getBoolean("enabled_native_v5", false); }
        catch (Throwable t) { return false; }
    }

    private int duration() {
        try { return Math.max(120, Math.min(1200, prefs.getInt("duration_v5", 500))); }
        catch (Throwable t) { return 500; }
    }

    // Small opt-in troubleshooting trace in Camera's own private files directory.
    // Records path names and timing only (no images, audio, camera data or identifiers).
    private void initTrace(ApplicationInfo app) {
        if (writer != null) return;
        try {
            if (app.dataDir == null) throw new IllegalStateException("camera data directory unavailable");
            traceFile = new File(new File(app.dataDir, "files"), "smoothzoom17t-debug.txt");
            writer = Executors.newSingleThreadExecutor(task -> {
                Thread t = new Thread(task, "SmoothZoomTrace");
                t.setDaemon(true);
                return t;
            });
            writer.execute(() -> {
                try {
                    File dir = traceFile.getParentFile();
                    if (dir != null && !dir.isDirectory()) dir.mkdirs();
                    try (FileOutputStream out = new FileOutputStream(traceFile, false)) {
                        out.write("SmoothZoom17T v0.5 native beta\n".getBytes(StandardCharsets.UTF_8));
                    }
                } catch (Throwable t) { Log.w(TAG, "Trace initialization failed", t); }
            });
        } catch (Throwable t) { Log.w(TAG, "Trace setup failed", t); }
    }

    private void info(String message) {
        if (traceCount.incrementAndGet() > MAX_TRACE) return;
        try { Log.w(TAG, message); } catch (Throwable ignored) {}
        try { log(Log.WARN, TAG, message); } catch (Throwable ignored) {}
        ExecutorService w = writer;
        File f = traceFile;
        if (w == null || f == null) return;
        String line = SystemClock.uptimeMillis() + " " + message + "\n";
        try {
            w.execute(() -> {
                try (FileOutputStream out = new FileOutputStream(f, true)) {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                } catch (Throwable ignored) {}
            });
        } catch (Throwable ignored) {}
    }
}
