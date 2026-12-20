package dev.smoothzoom.zt;

import android.animation.Animator;
import android.animation.ValueAnimator;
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
    // Main-thread only; temporarily yield to a native stream rather than fight it.
    private final WeakHashMap<Object,Long> nativeUntil=new WeakHashMap<>();
    private final AtomicInteger foreignGeneration=new AtomicInteger();
    // A real preset is identified by the verified native callback, NOT by a float
    // value (manual zoom can also pass 1x, 2x, etc.).
    private final WeakHashMap<Object,Preset> ownerPresets=new WeakHashMap<>();
    private final WeakHashMap<ValueAnimator,Preset> animatorPresets=new WeakHashMap<>();
    private final ThreadLocal<Preset> nativeCallback=new ThreadLocal<>();
    private Field nativeAnimator,fragmentMode,frameOwner,frameTarget,frameAction,endOwner,endTarget,endAction;
    private boolean presetReady;
    private int sequence;

    private static final class Preset {
        final int id,action,generation;
        final float target;
        WeakReference<Object> manager;
        boolean claimed,superseded,released;
        Preset(int id,float target,int action,int generation){
            this.id=id;this.target=target;this.action=action;this.generation=generation;
        }
    }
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

    @Override public void onPackageReady(PackageReadyParam param) {
        if (!CAMERA.equals(param.getPackageName()) || !CAMERA.equals(process) || !param.isFirstPackage() || installed) return;
        installed=true;
        main=new Handler(Looper.getMainLooper());
        ClassLoader loader=param.getClassLoader();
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

        try {
            installPresetHooks(loader);
        } catch(Throwable t) {
            info("V7_PRESET_UNAVAILABLE "+t.getClass().getSimpleName());
        }
        info("V7_READY enabled="+enabled()+" duration="+duration()+" presetHooks="+presetReady);

        // These are observation-only. Some builds route video through newer features,
        // so a diagnostic hit alone does not mean that smoothing was applied.
        observe(loader,"Fn.f","h",float.class,int.class);
        observe(loader,"jn.h","b",float.class,int.class);
        try { observe(loader,"Om.p","l",float.class,int.class,Class.forName("Cw.c",false,loader)); }
        catch (Throwable t) { info("Optional newer-path type unavailable."); }
    }
    private void info(String message) {
        try { Log.w(TAG,message); } catch (Throwable ignored) {}
        try { log(Log.WARN,TAG,message); } catch (Throwable ignored) {}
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
        try { return prefs!=null && prefs.getBoolean("enabled_replay_v7",false); }
        catch (Throwable t) { return false; }
    }
    private int duration() {
        try { return ZoomMath.duration(prefs.getInt("duration_replay_v7",300)); }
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
    private Field checkedField(Class<?> c,String name,Class<?> type)throws Exception{
        Field f=c.getDeclaredField(name);
        if(f.getType()!=type)throw new IllegalStateException("field type "+name);
        f.setAccessible(true);return f;
    }
    private Method checkedMethod(Class<?> c,String name,Class<?> ret,Class<?>... args)throws Exception{
        Method m=c.getDeclaredMethod(name,args);
        if(m.getReturnType()!=ret)throw new IllegalStateException("method type "+name);
        m.setAccessible(true);return m;
    }
    private void installPresetHooks(ClassLoader loader)throws Exception{
        // Resolve every signature before enabling ownership. These exact paths were
        // observed on this phone in v0.6; no global animator or camera2 hook.
        Class<?> j=Class.forName("P4.J",false,loader);
        Class<?> base=Class.forName("com.android.camera.fragment.h",false,loader);
        Class<?> x=Class.forName("P4.x",false,loader);
        Class<?> end=Class.forName("P4.J$e",false,loader);
        nativeAnimator=checkedField(j,"n",ValueAnimator.class);
        fragmentMode=checkedField(base,"mCurrentMode",int.class);
        frameOwner=checkedField(x,"a",j);
        frameTarget=checkedField(x,"b",float.class);
        frameAction=checkedField(x,"c",int.class);
        endOwner=checkedField(end,"g",j);
        endTarget=checkedField(end,"a",float.class);
        endAction=checkedField(end,"d",int.class);
        Method tt=checkedMethod(j,"tt",void.class,float.class,int.class,boolean.class);
        Method update=checkedMethod(x,"onAnimationUpdate",void.class,ValueAnimator.class);
        Method finish=checkedMethod(end,"onAnimationEnd",void.class,Animator.class);
        Method cancel=checkedMethod(end,"onAnimationCancel",void.class,Animator.class);
        hook(tt).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::presetEntry);
        hook(update).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->presetCallback(c,false,false));
        hook(finish).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->presetCallback(c,true,false));
        hook(cancel).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->presetCallback(c,true,true));
        presetReady=true;
    }
    private boolean onMain(){return Looper.myLooper()==Looper.getMainLooper();}
    private boolean knownPreset(float target){
        if(!Float.isFinite(target))return false;
        for(float p:new float[]{0.6f,1f,2f,5f,10f})if(Math.abs(p-target)<=Math.max(.035f,p*.015f))return true;
        return false;
    }
    private Object presetEntry(XposedInterface.Chain c)throws Throwable{
        if(!presetReady||!onMain()||c.getThisObject()==null)return c.proceed();
        Object owner=c.getThisObject();
        int mode,action;float target;
        try{
            mode=fragmentMode.getInt(owner);
            target=(Float)c.getArgs().get(0);action=(Integer)c.getArgs().get(1);
        }catch(Throwable t){return c.proceed();}
        Preset old=ownerPresets.remove(owner);
        if(old!=null)retire(old,"new request");
        if(!enabled()||mode!=162||!knownPreset(target))return c.proceed();
        Object before=null;
        try{before=nativeAnimator.get(owner);}catch(Throwable ignored){}
        Preset p=new Preset(++sequence,target,action,foreignGeneration.get());
        ownerPresets.put(owner,p);
        info("V7_PRESET id="+p.id+" target="+target+" action="+action);
        try{return c.proceed();}
        finally{
            // Associate only the exact stock animator assigned to fragment.n. A
            // synchronous first frame can also associate it via presetCallback.
            try{
                Object a=nativeAnimator.get(owner);
                if(a instanceof ValueAnimator && a!=before && ownerPresets.get(owner)==p){
                    Preset assigned=animatorPresets.get(a);
                    if(assigned==null||assigned==p)animatorPresets.put((ValueAnimator)a,p);
                }
            }catch(Throwable ignored){}
        }
    }
    private Object presetCallback(XposedInterface.Chain c,boolean terminal,boolean cancelled)throws Throwable{
        if(!presetReady||!onMain()||!(c.getArgs().get(0) instanceof ValueAnimator))return c.proceed();
        ValueAnimator animator=(ValueAnimator)c.getArgs().get(0);
        Preset p=animatorPresets.get(animator);
        if(p==null){
            // First synchronous update may occur before tt returns.
            try{
                Object cb=c.getThisObject();
                Object owner=(terminal?endOwner:frameOwner).get(cb);
                float target=(terminal?endTarget:frameTarget).getFloat(cb);
                int action=(terminal?endAction:frameAction).getInt(cb);
                Preset found=ownerPresets.get(owner);
                if(found!=null&&nativeAnimator.get(owner)==animator&&
                    Math.abs(target-found.target)<=EPS&&action==found.action){
                    p=found;animatorPresets.put(animator,p);
                }
            }catch(Throwable ignored){}
        }
        if(p==null)return c.proceed();
        if(cancelled)retire(p,"native cancel");
        Preset prior=nativeCallback.get();
        nativeCallback.set(p);
        try{return c.proceed();}
        finally{
            if(prior==null)nativeCallback.remove();else nativeCallback.set(prior);
            // Natural native end must not jump the actual zoom prematurely or
            // stop the v0.2 ramp. The queued ramp completes independently.
        }
    }
    private void retire(Preset p,String why){
        if(p.superseded)return;
        p.superseded=true;
        Object m=p.manager==null?null:p.manager.get();
        Ramp r=m==null?null:ramps.get(m);
        if(r!=null&&r.source==p){
            r.cancel();ramps.remove(m);
            info("V7_YIELD id="+p.id+" reason="+why);
        }
    }
    // null means pass through to stock. TRUE means the stock request has been
    // accepted by our single v0.2 ramp, or is a duplicate/stale native frame.
    private Boolean handlePreset(Preset p,Object manager,int action)throws Exception{
        if(p==null||p.released||action!=p.action)return null;
        if(p.claimed){
            // Do not block another manager after a mode/device change.
            if(p.manager==null||p.manager.get()!=manager){retire(p,"manager changed");p.released=true;return null;}
            return Boolean.TRUE;
        }
        if(p.superseded)return Boolean.TRUE;
        if(p.generation!=foreignGeneration.get()){p.released=true;return null;}
        Float target=safeTarget(manager,p.target);
        float current=(Float)getter.invoke(manager);
        if(target==null||!Float.isFinite(current)||current<=0){p.released=true;return null;}
        Ramp previous=ramps.get(manager);
        if(previous!=null){previous.cancel();ramps.remove(manager);if(previous.source!=null)retire(previous.source,"preset retarget");}
        nativeUntil.remove(manager);
        if(Math.abs(target-current)<=EPS){
            p.claimed=true;p.manager=new WeakReference<>(manager);
            info("V7_ALREADY_TARGET id="+p.id+" ratio="+current);
            return Boolean.TRUE;
        }
        Ramp ramp=new Ramp(manager,current,target,action,duration(),true,p);
        ramps.put(manager,ramp);
        if(!main.postDelayed(ramp,FRAME_MS)){
            ramps.remove(manager);p.released=true;return null;
        }
        p.manager=new WeakReference<>(manager);
        p.claimed=true;
        info("V7_RAMP id="+p.id+" from="+current+" to="+target+" duration="+ramp.duration);
        return Boolean.TRUE;
    }
    private Object onZoom(XposedInterface.Chain chain) throws Throwable {
        if (Boolean.TRUE.equals(replay.get())) return chain.proceed();
        Object manager=chain.getThisObject();
        if (manager==null || videoManager==null || !videoManager.isInstance(manager)) return chain.proceed();
        if (legacyCalls.incrementAndGet()<=60) info("VIDEO_ZOOM: target="+chain.getArgs().get(0)+
            " action="+chain.getArgs().get(1)+" main="+(Looper.myLooper()==Looper.getMainLooper()));
        // A native request on another thread wins over queued animation frames.
        if (Looper.myLooper()!=Looper.getMainLooper()) {
            foreignGeneration.incrementAndGet();
            return chain.proceed();
        }
        Ramp previous=ramps.get(manager);
        if (!enabled() || !alive(manager)) {
            if (previous!=null) {
                previous.cancel();ramps.remove(manager);
                if(previous.source!=null)previous.source.released=true;
            }
            nativeUntil.remove(manager);
            return chain.proceed();
        }
        try {
            float requested=(Float)chain.getArgs().get(0);
            int action=(Integer)chain.getArgs().get(1);
            Preset p=nativeCallback.get();
            if(p!=null){
                Boolean handled=handlePreset(p,manager,action);
                if(handled!=null)return handled;
            }
            // An input outside the verified callback wins over the old preset.
            // Its future known-native callbacks remain suppressed if already claimed.
            if(previous!=null&&previous.source!=null){
                retire(previous.source,"external zoom input");
                previous=null;
            }
            Float target=safeTarget(manager,requested);
            float now=(Float)getter.invoke(manager);
            boolean preset=ZoomMath.isPreset(requested);
            long clock=SystemClock.uptimeMillis();
            boolean previousLive=previous!=null && !previous.cancelled &&
                previous.generation==foreignGeneration.get();
            // A repeated preset must not restart an animation from a stale zoom value.
            if (previousLive && previous.preset && preset && target!=null &&
                Math.abs(previous.target-target)<=EPS && previous.action==action) {
                return Boolean.TRUE;
            }
            // A stream of intermediate updates (or user dragging) supersedes our preset.
            // Keep passing through until the stream has been quiet for 120 ms.
            Long until=nativeUntil.get(manager);
            if ((previousLive && previous.preset && !preset) ||
                (until!=null && clock<until)) {
                if (previous!=null) { previous.cancel(); ramps.remove(manager); }
                nativeUntil.put(manager,clock+120L);
                if (previousLive) info("NATIVE_HANDOFF: target="+requested+" action="+action);
            } else {
                nativeUntil.remove(manager);
                if (previous!=null) { previous.cancel(); ramps.remove(manager); }
                if (target!=null && Float.isFinite(now) && now>0 && Math.abs(target-now)>EPS) {
                    Ramp ramp=new Ramp(manager,now,target,action,duration(),preset,null);
                    ramps.put(manager,ramp);
                    // Avoid sending the old zoom ratio again right after a preset tap.
                    boolean queued=preset?main.postDelayed(ramp,FRAME_MS):main.post(ramp);
                    if (queued) {
                        if (rampCalls.incrementAndGet()<=40) info("RAMP: "+now+" -> "+target+
                            " in "+ramp.duration+" ms preset="+preset+" action="+action);
                        return Boolean.TRUE;
                    }
                    ramps.remove(manager);
                }
            }
        } catch (Throwable t) {
            if (previous!=null) { previous.cancel(); ramps.remove(manager); }
            info("Ramp skipped: "+t.getClass().getSimpleName());
        }
        return chain.proceed();
    }
    private final class Ramp implements Runnable {
        final WeakReference<Object> reference;
        final float start,target;
        final int action,duration,generation;
        final boolean preset;
        final Preset source;
        final long began=SystemClock.uptimeMillis();
        boolean cancelled;
        int sample;
        Ramp(Object manager,float start,float target,int action,int duration,boolean preset,Preset source) {
            reference=new WeakReference<>(manager);
            this.start=start; this.target=target; this.action=action; this.duration=duration;
            this.preset=preset; this.source=source; this.generation=foreignGeneration.get();
        }
        void cancel(){cancelled=true; main.removeCallbacks(this);}
        @Override public void run(){
            Object manager=reference.get();
            if(cancelled || manager==null || ramps.get(manager)!=this) return;
            if(generation!=foreignGeneration.get() || !enabled() || !alive(manager)){
                ramps.remove(manager);
                if(source!=null)retire(source,"state changed");
                return;
            }
            float progress=Math.min(1f,(SystemClock.uptimeMillis()-began)/(float)duration);
            try{
                float value=preset?ZoomMath.interpolatePreset(start,target,progress):ZoomMath.interpolate(start,target,progress);
                Float safe=safeTarget(manager,value);
                if(safe==null){ramps.remove(manager);if(source!=null)source.released=true;return;}
                if(preset){
                    // Never pull the zoom backwards if the camera has already moved
                    // ahead of our next scheduled frame. Preserve monotonicity and
                    // do not fight a range/physical-camera change.
                    float actual=(Float)getter.invoke(manager);
                    if(!Float.isFinite(actual)||actual<=0||
                        actual<Math.min(start,target)-EPS||actual>Math.max(start,target)+EPS){
                        ramps.remove(manager);if(source!=null)retire(source,"ratio outside ramp");
                        return;
                    }
                    boolean ahead=target>=start?safe<=actual:safe>=actual;
                    if(ahead){
                        if(progress<1f)main.postDelayed(this,FRAME_MS);else{
                            ramps.remove(manager);
                            if(source!=null)info("V7_DONE id="+source.id+" ratio="+actual);
                        }
                        return;
                    }
                }
                replay.set(true);
                Object accepted=setter.invoke(manager,safe,action);
                if(source!=null&&progress>=sample*.33f&&progress<1f){
                    sample++;
                    info("V7_STEP id="+source.id+" progress="+progress+" sent="+safe+" actual="+getter.invoke(manager)+" accepted="+accepted);
                }
                if(source!=null&&progress>=1f)
                    info("V7_DONE id="+source.id+" ratio="+getter.invoke(manager)+" accepted="+accepted);

            } catch(Throwable t){
                info("Ramp failed; cancelled: "+t.getClass().getSimpleName());
                ramps.remove(manager);if(source!=null)source.released=true;return;
            } finally {replay.remove();}
            if(progress<1f)main.postDelayed(this,FRAME_MS);
            else ramps.remove(manager);
        }
    }
}
