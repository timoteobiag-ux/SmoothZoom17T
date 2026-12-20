package dev.smoothzoom.zt;

import android.animation.Animator;
import android.animation.ValueAnimator;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.view.Choreographer;
import android.view.View;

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
    private static final long FRAME_MS=33L; // unchanged legacy/manual path
    private static final long MIN_PRESET_FRAME_NS=15_000_000L; // at most ~60 updates/sec
    private static final long NATIVE_END_MARGIN_MS=64L;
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
    private final ThreadLocal<Preset> constructingPreset=new ThreadLocal<>();
    private Method nativeEnd,indexNativeEnd;
    private Choreographer frameClock;
    private Field nativeAnimator,fragmentMode,frameOwner,frameTarget,frameAction,endOwner,endTarget,endAction;
    private Field indexAnimator,indexTagRatio,indexFrameTarget,indexEndOwner,indexEndTarget;
    private boolean presetReady,indexReady,managerReady;
    private int sequence;

    private static final class Preset {
        final int id,action,generation,duration;
        final float target;
        final boolean index;
        WeakReference<Object> manager,owner;
        Object deferredListener;
        ValueAnimator deferredAnimator;
        boolean claimed,superseded,released,deliveringEnd,terminalDelivered;
        Preset(int id,float target,int action,int generation,int duration,Object owner,boolean index){
            this.index=index;
            this.id=id;this.target=target;this.action=action;this.generation=generation;
            this.duration=duration;this.owner=new WeakReference<>(owner);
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
            managerReady=true;
            info("READY: camera zoom manager r9.e.F0(float,int) and video subclass s9.L matched.");
        } catch (Throwable t) {
            info("UNSUPPORTED zoom manager: "+t);
        }

        try {
            if(managerReady)installPresetHooks(loader);
        } catch(Throwable t) {
            info("V9_PRESET_UNAVAILABLE "+t.getClass().getSimpleName());
        }
        if(managerReady)try{installIndexHooks(loader);}catch(Throwable t){
            info("V9_INDEX_UNAVAILABLE "+t.getClass().getSimpleName());
        }
        if(presetReady||indexReady)try{
            Class<?> config=Class.forName("B0.d",false,loader);
            Method configure=checkedMethod(config,"i",void.class,ValueAnimator.class);
            hook(configure).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::configurePreset);
        }catch(Throwable t){info("V9_CLOCK_UNAVAILABLE; using completion guard");}
        info("V9_READY enabled="+enabled()+" duration="+duration()+" presetHooks="+presetReady+" indexHooks="+indexReady);
        if(managerReady)try{
            Method direct=checkedMethod(setter.getDeclaringClass(),"setZoomRatio",void.class,float.class);
            hook(direct).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->{
                // Observation only: do not intercept direct camera state changes.
                if(onMain()&&!Boolean.TRUE.equals(replay.get())){
                    Ramp r=ramps.get(c.getThisObject());
                    if(r!=null&&r.source!=null&&r.directChanges++<8)
                        info("V9_DIRECT_RATIO id="+r.source.id+" requested="+c.getArgs().get(0)+" lastSent="+r.lastSent);
                }
                return c.proceed();
            });
        }catch(Throwable t){info("V9_DIRECT_OBSERVER_UNAVAILABLE");}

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
        nativeEnd=finish;
        Method cancel=checkedMethod(end,"onAnimationCancel",void.class,Animator.class);
        hook(tt).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::presetEntry);
        hook(update).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->presetCallback(c,false,false,false));
        hook(finish).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->presetCallback(c,true,false,false));
        hook(cancel).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->presetCallback(c,true,true,false));
        presetReady=true;
    }
    // The visible numbered preset strip is NOT the P4.J animator. On this
    // camera build ZoomIndexButtonsLayout.onClick calls P4.d.Js(View), which
    // constructs P4.d.e and delivers frames via P4.a with action 4. The preset
    // target is the Float in the exact h0.b tag; manual drag never uses Js.
    private void installIndexHooks(ClassLoader loader)throws Exception{
        Class<?> d=Class.forName("P4.d",false,loader);
        Class<?> base=Class.forName("com.android.camera.fragment.h",false,loader);
        Class<?> frame=Class.forName("P4.a",false,loader);
        Class<?> end=Class.forName("P4.c",false,loader);
        Class<?> tag=Class.forName("h0.b",false,loader);
        fragmentMode=checkedField(base,"mCurrentMode",int.class);
        indexAnimator=checkedField(d,"e",ValueAnimator.class);
        indexTagRatio=checkedField(tag,"b",Object.class);
        indexFrameTarget=checkedField(frame,"b",float.class);
        indexEndOwner=checkedField(end,"b",d);
        indexEndTarget=checkedField(end,"a",float.class);
        Method click=checkedMethod(d,"Js",void.class,View.class);
        Method update=checkedMethod(frame,"onAnimationUpdate",void.class,ValueAnimator.class);
        indexNativeEnd=checkedMethod(end,"onAnimationEnd",void.class,Animator.class);
        Method cancel=checkedMethod(end,"onAnimationCancel",void.class,Animator.class);
        hook(click).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::indexEntry);
        hook(update).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->presetCallback(c,false,false,true));
        hook(indexNativeEnd).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->presetCallback(c,true,false,true));
        hook(cancel).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->presetCallback(c,true,true,true));
        indexReady=true;
        info("V9_INDEX_HOOKS_READY P4.d.Js / P4.a / P4.c action=4");
    }
    private Field animatorField(Preset p){return p.index?indexAnimator:nativeAnimator;}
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
        return enterPreset(c,owner,mode,target,action,false);
    }
    private Object indexEntry(XposedInterface.Chain c)throws Throwable{
        if(!indexReady||!onMain()||c.getThisObject()==null)return c.proceed();
        Object owner=c.getThisObject();
        int mode=-1;Float target=null;
        try{
            mode=fragmentMode.getInt(owner);
            Object arg=c.getArgs().get(0);
            Object tag=arg instanceof View?((View)arg).getTag():null;
            if(tag!=null&&indexTagRatio.getDeclaringClass().isInstance(tag)){
                Object ratio=indexTagRatio.get(tag);
                if(ratio instanceof Float)target=(Float)ratio;
            }
        }catch(Throwable ignored){}
        if(target==null)return c.proceed();
        return enterPreset(c,owner,mode,target,4,true);
    }
    private Object enterPreset(XposedInterface.Chain c,Object owner,int mode,float target,int action,boolean index)throws Throwable{
        Preset old=ownerPresets.get(owner);
        // An index click may be ignored by the stock camera (disabled controls,
        // invalid mode or busy module). Leave the previous animation intact
        // until the click actually constructs a new animator.
        if(!index&&old!=null){ownerPresets.remove(owner);retire(old,"new request");}
        if(!enabled()||mode!=162||!knownPreset(target))return c.proceed();
        Object before=null;
        Field field=index?indexAnimator:nativeAnimator;
        try{before=field.get(owner);}catch(Throwable ignored){}
        Preset p=new Preset(++sequence,target,action,foreignGeneration.get(),duration(),owner,index);
        ownerPresets.put(owner,p);
        info("V9_PRESET id="+p.id+" source="+(index?"INDEX":"TOGGLE")+" target="+target+" action="+action);
        Preset prior=constructingPreset.get();
        constructingPreset.set(p);
        try{return c.proceed();}
        finally{
            if(prior==null)constructingPreset.remove();else constructingPreset.set(prior);
            // Associate only the exact stock animator assigned to the fragment. A
            // synchronous first frame can also associate it via presetCallback.
            try{
                Object a=field.get(owner);
                if(a instanceof ValueAnimator && a!=before && ownerPresets.get(owner)==p){
                    Preset assigned=animatorPresets.get(a);
                    if(assigned==null||assigned==p)animatorPresets.put((ValueAnimator)a,p);
                    if(index&&old!=null)retire(old,"new index request");
                }else if(index&&ownerPresets.get(owner)==p&&!p.claimed){
                    if(old!=null&&!old.superseded)ownerPresets.put(owner,old);
                    else ownerPresets.remove(owner);
                }
            }catch(Throwable ignored){}
        }
    }
    // This particular Xiaomi helper runs after animator construction and BEFORE
    // start(). It only sets its duration scale. Restrict changes to the exact
    // animator created by the verified video preset entry; no global hook.
    private Object configurePreset(XposedInterface.Chain c)throws Throwable{
        Object result=c.proceed();
        Preset p=constructingPreset.get();
        if(p==null||p.superseded||!onMain()||(p.index?!indexReady:!presetReady))return result;
        try{
            Object owner=p.owner.get(),arg=c.getArgs().get(0);
            if(owner!=null&&arg instanceof ValueAnimator&&animatorField(p).get(owner)==arg){
                ValueAnimator a=(ValueAnimator)arg;
                animatorPresets.put(a,p);
                long stock=a.getDuration();
                a.setDuration(p.duration+NATIVE_END_MARGIN_MS);
                info("V9_NATIVE_CLOCK id="+p.id+" stock="+stock+" aligned="+a.getDuration());
            }
        }catch(Throwable t){info("V9_CLOCK_SKIP "+t.getClass().getSimpleName());}
        return result;
    }
    private Ramp ownedRamp(Preset p){
        Object m=p.manager==null?null:p.manager.get();
        Ramp r=m==null?null:ramps.get(m);
        return r!=null&&r.source==p&&!r.cancelled?r:null;
    }
    // The original end listener does more than submit the final ratio: it resets
    // Xiaomi state and releases native zoom UI flags. If it arrives early, run
    // it once after our final frame (or on a genuine manual handoff).
    private void flushEnd(Preset p){
        if(p==null||p.deferredListener==null)return;
        Object cb=p.deferredListener;ValueAnimator a=p.deferredAnimator;
        p.deferredListener=null;p.deferredAnimator=null;
        Preset prior=nativeCallback.get();
        try{
            Object owner=p.owner.get();
            if(owner==null||animatorField(p).get(owner)!=a||fragmentMode.getInt(owner)!=162||p.terminalDelivered)return;
            p.deliveringEnd=true;
            // Preserve ownership even if the framework bypasses the hook on
            // reflective calls; the end callback's target must not be replayed.
            nativeCallback.set(p);
            (p.index?indexNativeEnd:nativeEnd).invoke(cb,a);
            p.terminalDelivered=true;
            info("V9_END_RELEASE id="+p.id);
        }catch(Throwable t){info("V9_END_RELEASE_FAIL id="+p.id+" "+t.getClass().getSimpleName());}
        finally{
            p.deliveringEnd=false;
            if(prior==null)nativeCallback.remove();else nativeCallback.set(prior);
        }
    }
    private Object presetCallback(XposedInterface.Chain c,boolean terminal,boolean cancelled,boolean index)throws Throwable{
        if((index?!indexReady:!presetReady)||!onMain()||!(c.getArgs().get(0) instanceof ValueAnimator))return c.proceed();
        ValueAnimator animator=(ValueAnimator)c.getArgs().get(0);
        Preset p=animatorPresets.get(animator);
        if(p==null){
            // First synchronous update may occur before tt returns.
            try{
                Object cb=c.getThisObject();
                // P4.a has no owning fragment field. Only accept the active
                // construction context + exact animator and target, never a
                // matching numeric zoom value by itself.
                Preset building=constructingPreset.get();
                Object owner=index?(terminal?indexEndOwner.get(cb):
                    (building!=null&&building.index?building.owner.get():null)):
                    (terminal?endOwner:frameOwner).get(cb);
                float target=(index?(terminal?indexEndTarget:indexFrameTarget):
                    (terminal?endTarget:frameTarget)).getFloat(cb);
                int action=index?4:(terminal?endAction:frameAction).getInt(cb);
                Preset found=owner==null?null:ownerPresets.get(owner);
                if(found!=null&&found.index==index&&animatorField(found).get(owner)==animator&&
                    Math.abs(target-found.target)<=EPS&&action==found.action){
                    p=found;animatorPresets.put(animator,p);
                }
            }catch(Throwable ignored){}
        }
        if(p==null||p.index!=index)return c.proceed();
        if(terminal){
            // Stale listeners reference owner.n, not the Animator parameter,
            // and must not remove a newer preset's listeners or reset its state.
            try{
                Object owner=(index?indexEndOwner:endOwner).get(c.getThisObject());
                if(owner!=null&&animatorField(p).get(owner)!=animator){
                    info("V9_STALE_END id="+p.id);
                    return null;
                }
            }catch(Throwable ignored){}
            if(p.terminalDelivered)return null;
            if(cancelled){
                p.deferredListener=null;p.deferredAnimator=null;
                retire(p,"native cancel");
            }else if(!p.deliveringEnd&&ownedRamp(p)!=null&&enabled()){
                p.deferredListener=c.getThisObject();p.deferredAnimator=animator;
                info("V9_END_DEFER id="+p.id);
                return null;
            }
        }
        Preset prior=nativeCallback.get();
        nativeCallback.set(p);
        try{return c.proceed();}
        finally{
            if(prior==null)nativeCallback.remove();else nativeCallback.set(prior);
            if(terminal)p.terminalDelivered=true;
        }
    }
    private void retire(Preset p,String why){
        if(p.superseded)return;
        p.superseded=true;
        Object m=p.manager==null?null:p.manager.get();
        Ramp r=m==null?null:ramps.get(m);
        if(r!=null&&r.source==p){
            r.cancel();ramps.remove(m);
            info("V9_YIELD id="+p.id+" reason="+why);
        }
        // Complete cleanup before processing a new user gesture, never after it.
        if(m!=null&&alive(m)&&enabled())flushEnd(p);
        else {p.deferredListener=null;p.deferredAnimator=null;}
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
            info("V9_ALREADY_TARGET id="+p.id+" ratio="+current);
            return Boolean.TRUE;
        }
        Ramp ramp=new Ramp(manager,current,target,action,p.duration,true,p);
        ramps.put(manager,ramp);
        if(!ramp.schedule()){
            ramps.remove(manager);p.released=true;return null;
        }
        p.manager=new WeakReference<>(manager);
        p.claimed=true;
        info("V9_RAMP id="+p.id+" source="+(p.index?"INDEX":"TOGGLE")+" from="+current+" to="+target+" duration="+ramp.duration);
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
                if(previous.source!=null){
                    previous.source.released=true;
                    previous.source.deferredListener=null;
                    previous.source.deferredAnimator=null;
                }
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
            // A second request in the same preset action stream, within the
            // active transition, is redundant. Manual actions (e.g. 3/6),
            // out-of-range requests and new verified preset taps still win.
            if(previous!=null&&previous.source!=null&&!previous.cancelled&&
                previous.generation==foreignGeneration.get()&&action==previous.action&&
                (action==0||action==25||(previous.source.index&&action==4))&&Float.isFinite(requested)&&
                requested>=Math.min(previous.start,previous.target)-EPS&&
                requested<=Math.max(previous.start,previous.target)+EPS){
                if(previous.duplicates++<4)info("V9_DUPLICATE id="+previous.source.id+" requested="+requested+" action="+action);
                return Boolean.TRUE;
            }
            // Manual input / other native sources keep the v0.7 handoff path.
            if(previous!=null&&previous.source!=null){
                info("V9_EXTERNAL id="+previous.source.id+" requested="+requested+" action="+action);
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
                    boolean queued=preset?ramp.schedule():main.post(ramp);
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
    private final class Ramp implements Runnable, Choreographer.FrameCallback {
        final WeakReference<Object> reference;
        final float start,target;
        final int action,duration,generation;
        final boolean preset;
        final Preset source;
        final long began=SystemClock.uptimeMillis();
        boolean cancelled;
        int sample,duplicates,frames,skipped,reversals,directChanges;
        long lastFrameNs=Long.MIN_VALUE;
        float lastSent,lastObserved;
        Ramp(Object manager,float start,float target,int action,int duration,boolean preset,Preset source) {
            reference=new WeakReference<>(manager);
            this.start=start; this.target=target; this.action=action; this.duration=duration;
            this.preset=preset; this.source=source; this.generation=foreignGeneration.get();
            lastSent=start;lastObserved=start;
        }
        boolean schedule(){
            if(cancelled)return false;
            if(source!=null)try{
                if(frameClock==null)frameClock=Choreographer.getInstance();
                frameClock.postFrameCallback(this);return true;
            }catch(Throwable t){/* retain proven v0.7 scheduling if unavailable */}
            return main.postDelayed(this,FRAME_MS);
        }
        void cancel(){
            cancelled=true;main.removeCallbacks(this);
            if(frameClock!=null)try{frameClock.removeFrameCallback(this);}catch(Throwable ignored){}
        }
        @Override public void doFrame(long frameTimeNanos){
            if(cancelled)return;
            // At 120 Hz do not submit 120 camera requests/sec. Keep the
            // same wall-clock easing while following display vsync.
            if(lastFrameNs!=Long.MIN_VALUE&&frameTimeNanos-lastFrameNs<MIN_PRESET_FRAME_NS&&
                SystemClock.uptimeMillis()-began<duration){
                schedule();return;
            }
            lastFrameNs=frameTimeNanos;
            run();
        }
        void complete(Object manager){
            if(ramps.get(manager)==this)ramps.remove(manager);
            if(source!=null)flushEnd(source);
        }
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
                if(safe==null){if(source!=null)source.released=true;complete(manager);return;}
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
                    boolean up=target>=start;
                    if((up&&actual<lastObserved-EPS)||(!up&&actual>lastObserved+EPS)){
                        if(source!=null&&reversals++<8)info("V9_RATIO_REVERSE id="+source.id+
                            " previous="+lastObserved+" actual="+actual+" lastSent="+lastSent);
                    }
                    lastObserved=actual;
                    // Guard both actual manager ratio and our previous command:
                    // asynchronous stock state changes cannot make the emitted
                    // request sequence reverse or repeat obsolete values.
                    if(source!=null&&(up?safe<lastSent:safe>lastSent)){
                        if(source!=null)retire(source,"range changed against ramp");
                        else complete(manager);
                        return;
                    }
                    boolean ahead=source!=null?(up?safe<=Math.max(actual,lastSent):safe>=Math.min(actual,lastSent)):
                        (up?safe<=actual:safe>=actual);
                    // Exact finish may retry once when the manager lags, without
                    // sending a ratio behind the current manager position.
                    boolean finalRetry=source!=null&&progress>=1f&&Math.abs(safe-target)<=EPS&&
                        (up?actual<safe:actual>safe)&&Math.abs(lastSent-safe)<=EPS;
                    if(ahead&&!finalRetry){
                        skipped++;
                        if(progress<1f){
                            if(!schedule()){if(source!=null)source.released=true;complete(manager);}
                        }else{
                            if(source!=null)info("V9_DONE id="+source.id+" ratio="+actual+" frames="+frames+
                                " skipped="+skipped+" reversals="+reversals);
                            complete(manager);
                        }
                        return;
                    }
                }
                replay.set(true);
                Object accepted=setter.invoke(manager,safe,action);
                if(preset){lastSent=safe;frames++;}
                if(source!=null){
                    float after=(Float)getter.invoke(manager);
                    if((target>=start&&after<lastObserved-EPS)||(target<start&&after>lastObserved+EPS)){
                        if(reversals++<8)info("V9_RATIO_REVERSE id="+source.id+
                            " before="+lastObserved+" after="+after+" sent="+safe);
                    }
                    lastObserved=after;
                }
                if(source!=null&&progress>=sample*.25f&&progress<1f){
                    sample++;
                    info("V9_STEP id="+source.id+" progress="+progress+" sent="+safe+" actual="+getter.invoke(manager)+" accepted="+accepted);
                }
                if(source!=null&&progress>=1f)
                    info("V9_DONE id="+source.id+" ratio="+getter.invoke(manager)+" accepted="+accepted+
                        " frames="+frames+" skipped="+skipped+" reversals="+reversals);

            } catch(Throwable t){
                info("Ramp failed; cancelled: "+t.getClass().getSimpleName());
                if(source!=null)source.released=true;replay.remove();complete(manager);return;
            } finally {replay.remove();}
            if(progress<1f){
                if(!schedule()){if(source!=null)source.released=true;complete(manager);}
            }else complete(manager);
        }
    }
}
