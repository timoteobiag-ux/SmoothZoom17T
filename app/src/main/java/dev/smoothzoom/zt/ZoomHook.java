package dev.smoothzoom.zt;

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * Camera-only, independently authored experimental hook for MiuiCamera 6.7.000480.0.
 * This intentionally does not hook HAL limits, system_server, or camera lens switches.
 */
public final class ZoomHook extends XposedModule {
    private static final String TAG="SmoothZoom17T";
    private static final String CAMERA="com.android.camera";
    private static final String GROUP="settings";
    private static final long FRAME_MS=33L;
    private static final float EPS=0.002f;
    private final ThreadLocal<Boolean> replay=ThreadLocal.withInitial(()->false);
    private final WeakHashMap<Object,Ramp> ramps=new WeakHashMap<>();
    private final AtomicInteger legacyCalls=new AtomicInteger();
    private final AtomicInteger rampCalls=new AtomicInteger();
    private Handler main;
    private Method setter, getter, rangeGetter, isAlive;
    private Field ownerField;
    private Class<?> videoManager;
    private SharedPreferences prefs;
    private boolean installed;
    private String process="";

    @Override public void onModuleLoaded(ModuleLoadedParam param) {
        process=param.getProcessName();
    }

    @Override public void onPackageLoaded(PackageLoadedParam param) {
        if (!CAMERA.equals(param.getPackageName()) || !CAMERA.equals(process) || installed) return;
        installed=true;
        main=new Handler(Looper.getMainLooper());
        ClassLoader loader=param.getDefaultClassLoader();
        try { prefs=getRemotePreferences(GROUP); } catch (Throwable t) {
            info("Settings unavailable; leaving smoothing disabled.");
        }
        try {
            Class<?> manager=Class.forName("r9.e",false,loader);
            videoManager=Class.forName("s9.L",false,loader);
            if (!manager.isAssignableFrom(videoManager)) throw new IllegalStateException("Video manager hierarchy changed.");
            setter=manager.getDeclaredMethod("F0",float.class,int.class);
            getter=manager.getDeclaredMethod("k1");
            rangeGetter=manager.getDeclaredMethod("P0");
            ownerField=manager.getDeclaredField("b");
            Class<?> cameraModule=Class.forName("com.android.camera.module.b0",false,loader);
            isAlive=cameraModule.getMethod("isDeviceAndModuleAlive");
            if (setter.getReturnType()!=boolean.class || getter.getReturnType()!=float.class ||
                rangeGetter.getReturnType()!=Range.class || isAlive.getReturnType()!=boolean.class)
                throw new IllegalStateException("Camera method signatures differ.");
            setter.setAccessible(true); getter.setAccessible(true); rangeGetter.setAccessible(true);
            ownerField.setAccessible(true); isAlive.setAccessible(true);
            hook(setter).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::onZoom);
            info("READY: camera zoom manager r9.e.F0(float,int) and video subclass s9.L matched.");
        } catch (Throwable t) {
            info("UNSUPPORTED zoom manager: "+t);
        }

        // These are observation-only. Some builds route video through newer features,
        // so a diagnostic hit alone does not mean that smoothing was applied.
        observe(loader,"Fn.f","h",float.class,int.class);
        observe(loader,"jn.h","b",float.class,int.class);
        try { observe(loader,"Om.p","l",float.class,int.class,Class.forName("Cw.c",false,loader)); }
        catch (Throwable t) { info("Optional newer-path type unavailable."); }
    }
    private void info(String message) {
        try { log(Log.INFO,TAG,message); } catch (Throwable ignored) { Log.i(TAG,message); }
    }
    private void observe(ClassLoader loader,String cls,String name,Class<?>... types) {
        try {
            Method method=Class.forName(cls,false,loader).getDeclaredMethod(name,types);
            AtomicInteger count=new AtomicInteger();
            hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->{
                int i=count.incrementAndGet();
                if (i<=8) info("OBSERVE "+cls+"."+name+" args="+c.getArgs().subList(0,2));
                return c.proceed();
            });
            info("Observer ready: "+cls+"."+name);
        } catch (Throwable t) { info("Optional observer unavailable: "+cls+"."+name); }
    }
    private boolean enabled() {
        try { return prefs!=null && prefs.getBoolean("enabled",false); }
        catch (Throwable t) { return false; }
    }
    private int duration() {
        try { return ZoomMath.duration(prefs.getInt("duration",300)); }
        catch (Throwable t) { return 300; }
    }
    private boolean alive(Object manager) {
        try {
            Object raw=ownerField.get(manager);
            Object owner=raw instanceof WeakReference?((WeakReference<?>)raw).get():null;
            return owner!=null && Boolean.TRUE.equals(isAlive.invoke(owner));
        } catch (Throwable t) {return false;}
    }
    @SuppressWarnings("unchecked")
    private Float safeTarget(Object manager,float target) throws Exception {
        if (!Float.isFinite(target)) return null;
        Object rawRange=rangeGetter.invoke(manager);
        if (!(rawRange instanceof Range)) return null;
        Range<?> range=(Range<?>)rawRange;
        if (!(range.getLower() instanceof Float) || !(range.getUpper() instanceof Float)) return null;
        float lo=(Float)range.getLower(),hi=(Float)range.getUpper();
        if (!Float.isFinite(lo)||!Float.isFinite(hi)||lo<=0||hi<lo) return null;
        return ZoomMath.clamp(target,lo,hi);
    }
    private Object onZoom(XposedInterface.Chain chain) throws Throwable {
        if (Boolean.TRUE.equals(replay.get())) return chain.proceed();
        Object manager=chain.getThisObject();
        if (manager==null || videoManager==null || !videoManager.isInstance(manager)) return chain.proceed();
        if (legacyCalls.incrementAndGet()<=16) info("VIDEO_ZOOM: target="+chain.getArgs().get(0)+
            " action="+chain.getArgs().get(1)+" main="+(Looper.myLooper()==Looper.getMainLooper()));
        // No cross-thread interception; avoid holding or delaying camera worker threads.
        if (Looper.myLooper()!=Looper.getMainLooper()) return chain.proceed();
        Ramp previous=ramps.get(manager);
        if (previous!=null) previous.cancel();
        if (!enabled() || !alive(manager)) return chain.proceed();
        try {
            float requested=(Float)chain.getArgs().get(0);
            int action=(Integer)chain.getArgs().get(1);
            Float target=safeTarget(manager,requested);
            float now=(Float)getter.invoke(manager);
            if (target!=null && Float.isFinite(now) && Math.abs(target-now)>EPS) {
                Ramp ramp=new Ramp(manager,now,target,action,duration());
                ramps.put(manager,ramp);
                if (main.post(ramp)) {
                    if (rampCalls.incrementAndGet()<=20) info("RAMP: "+now+" → "+target+" in "+ramp.duration+" ms");
                    // F0 returns boolean. A queued change is reported as accepted; replay
                    // still passes through the stock validation and device-alive checks.
                    return Boolean.TRUE;
                }
                ramps.remove(manager);
            }
        } catch (Throwable t) {
            info("Ramp skipped: "+t.getClass().getSimpleName());
        }
        return chain.proceed();
    }
    private final class Ramp implements Runnable {
        final WeakReference<Object> reference;
        final float start,target;
        final int action,duration;
        final long began=SystemClock.uptimeMillis();
        boolean cancelled;
        Ramp(Object manager,float start,float target,int action,int duration) {
            reference=new WeakReference<>(manager);
            this.start=start; this.target=target; this.action=action; this.duration=duration;
        }
        void cancel(){cancelled=true; main.removeCallbacks(this);}
        @Override public void run(){
            Object manager=reference.get();
            if(cancelled || manager==null || ramps.get(manager)!=this) return;
            if(!enabled()||!alive(manager)){ramps.remove(manager);return;}
            float progress=Math.min(1f,(SystemClock.uptimeMillis()-began)/(float)duration);
            try{
                float value=ZoomMath.interpolate(start,target,progress);
                Float safe=safeTarget(manager,value);
                if(safe==null){ramps.remove(manager);return;}
                replay.set(true);
                setter.invoke(manager,safe,action);
            } catch(Throwable t){
                info("Ramp failed; cancelled: "+t.getClass().getSimpleName());
                ramps.remove(manager); return;
            } finally {replay.remove();}
            if(progress<1f)main.postDelayed(this,FRAME_MS);
            else ramps.remove(manager);
        }
    }
}
