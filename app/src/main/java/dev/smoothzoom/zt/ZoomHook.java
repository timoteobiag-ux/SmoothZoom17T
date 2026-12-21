package dev.smoothzoom.zt;

import android.animation.Animator;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * Independently authored module for Camera 6.7.000480.0.
 * Presets: change the camera's own animator before start; never replay its
 * frames, replace its listeners, defer its end callback or force lens switches.
 * Manual input: retain the proven legacy smoothing path outside native presets.
 */
public final class ZoomHook extends XposedModule {
    private static final String TAG="SmoothZoom17T", CAMERA="com.android.camera";
    private static final int VIDEO_MODE=162;
    private static final float EPS=.002f;
    private static final long FRAME_MS=33L;

    private final ThreadLocal<Boolean> replay=ThreadLocal.withInitial(()->false);
    private final ThreadLocal<Entry> constructing=new ThreadLocal<>();
    private final ThreadLocal<Integer> nativeDepth=ThreadLocal.withInitial(()->0);
    private final ThreadLocal<NativeRun> nativeRun=new ThreadLocal<>();
    // All maps below are confined to the camera's main thread.
    private final WeakHashMap<ValueAnimator,NativeRun> nativeRuns=new WeakHashMap<>();
    private final WeakHashMap<Object,ManualRamp> manualRamps=new WeakHashMap<>();
    private final WeakHashMap<Object,Long> nativeUntil=new WeakHashMap<>();
    private final AtomicInteger foreignGeneration=new AtomicInteger();

    private Handler main;
    private SharedPreferences prefs;
    private Method setter,getter,rangeGetter,isAlive;
    private Field managerOwner,fragmentMode,indexAnimator,toggleAnimator,indexTagRatio;
    private Class<?> videoManager;
    private boolean installed,managerReady,configReady,indexReady,toggleReady;
    private int sequence,manualLogs;
    private String process="";

    private static final class Entry {
        final Object owner,oldAnimator;
        final Field field;
        final float target;
        final int action;
        final boolean index;
        Entry(Object owner,Object oldAnimator,Field field,float target,int action,boolean index){
            this.owner=owner;this.oldAnimator=oldAnimator;this.field=field;
            this.target=target;this.action=action;this.index=index;
        }
    }
    private static final class NativeRun {
        final int id,action,duration;
        final float target;
        final long began=SystemClock.uptimeMillis();
        final String source;
        final boolean modified;
        float lastRequested=Float.NaN,lastActual=Float.NaN;
        int direction,frames,requestedReversals,actualReversals,rejected,nextSample;
        NativeRun(int id,Entry e,int duration,boolean modified){
            this.id=id;this.action=e.action;this.target=e.target;this.duration=duration;
            this.source=e.index?"INDEX":"TOGGLE";this.modified=modified;
        }
    }

    @Override public void onModuleLoaded(ModuleLoadedParam p){process=p.getProcessName();}
    @Override public void onPackageReady(PackageReadyParam p){
        if(installed||!CAMERA.equals(p.getPackageName())||!CAMERA.equals(process)||!p.isFirstPackage())return;
        installed=true;
        main=new Handler(Looper.getMainLooper());
        ClassLoader loader=p.getClassLoader();
        try{prefs=getRemotePreferences("settings");}catch(Throwable t){info("V10_SETTINGS_UNAVAILABLE");}
        try{
            Class<?> manager=Class.forName("r9.e",false,loader);
            videoManager=Class.forName("s9.L",false,loader);
            if(!manager.isAssignableFrom(videoManager))throw new IllegalStateException("video hierarchy");
            setter=checkedMethod(manager,"F0",boolean.class,float.class,int.class);
            getter=checkedMethod(manager,"k1",float.class);
            rangeGetter=checkedMethod(manager,"P0",Range.class);
            managerOwner=checkedField(manager,"b",WeakReference.class);
            Class<?> module=Class.forName("com.android.camera.module.b0",false,loader);
            isAlive=module.getMethod("isDeviceAndModuleAlive");
            if(isAlive.getReturnType()!=boolean.class)throw new IllegalStateException("alive type");
            isAlive.setAccessible(true);
            managerReady=true;
        }catch(Throwable t){info("V10_MANAGER_UNAVAILABLE "+t.getClass().getSimpleName());}
        if(managerReady)try{
            Class<?> base=Class.forName("com.android.camera.fragment.h",false,loader);
            fragmentMode=checkedField(base,"mCurrentMode",int.class);
            Method configure=checkedMethod(Class.forName("B0.d",false,loader),"i",void.class,ValueAnimator.class);
            hook(configure).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::configurePreset);
            configReady=true;
        }catch(Throwable t){info("V10_CONFIG_UNAVAILABLE "+t.getClass().getSimpleName());}
        if(configReady){
            try{installIndex(loader);}catch(Throwable t){info("V10_INDEX_UNAVAILABLE "+t.getClass().getSimpleName());}
            try{installToggle(loader);}catch(Throwable t){info("V10_TOGGLE_UNAVAILABLE "+t.getClass().getSimpleName());}
        }
        // Safety: if the numbered path cannot be fully identified, don't install
        // the legacy manager replay on a changed/unverified camera build.
        if(indexReady&&managerReady)try{
            hook(setter).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::onZoom);
        }catch(Throwable t){info("V10_MANUAL_UNAVAILABLE "+t.getClass().getSimpleName());}
        info("V10_READY enabled="+enabled()+" duration="+duration()+" indexHooks="+indexReady+" toggleHooks="+toggleReady+" curve=cubic-ease-out");
    }
    private void installIndex(ClassLoader loader)throws Exception{
        Class<?> owner=Class.forName("P4.d",false,loader);
        Class<?> tag=Class.forName("h0.b",false,loader);
        Class<?> frame=Class.forName("P4.a",false,loader);
        Class<?> end=Class.forName("P4.c",false,loader);
        indexAnimator=checkedField(owner,"e",ValueAnimator.class);
        indexTagRatio=checkedField(tag,"b",Object.class);
        Method entry=checkedMethod(owner,"Js",void.class,View.class);
        Method update=checkedMethod(frame,"onAnimationUpdate",void.class,ValueAnimator.class);
        Method finish=checkedMethod(end,"onAnimationEnd",void.class,Animator.class);
        Method cancel=checkedMethod(end,"onAnimationCancel",void.class,Animator.class);
        hook(update).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->nativeCallback(c,0));
        hook(finish).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->nativeCallback(c,1));
        hook(cancel).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->nativeCallback(c,2));
        hook(entry).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::indexEntry);
        indexReady=true;
    }
    private void installToggle(ClassLoader loader)throws Exception{
        Class<?> owner=Class.forName("P4.J",false,loader);
        Class<?> frame=Class.forName("P4.x",false,loader);
        Class<?> end=Class.forName("P4.J$e",false,loader);
        toggleAnimator=checkedField(owner,"n",ValueAnimator.class);
        Method entry=checkedMethod(owner,"tt",void.class,float.class,int.class,boolean.class);
        Method update=checkedMethod(frame,"onAnimationUpdate",void.class,ValueAnimator.class);
        Method finish=checkedMethod(end,"onAnimationEnd",void.class,Animator.class);
        Method cancel=checkedMethod(end,"onAnimationCancel",void.class,Animator.class);
        hook(update).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->nativeCallback(c,0));
        hook(finish).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->nativeCallback(c,1));
        hook(cancel).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->nativeCallback(c,2));
        hook(entry).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::toggleEntry);
        toggleReady=true;
    }
    private Object indexEntry(XposedInterface.Chain c)throws Throwable{
        Entry entry=null;
        if(indexReady&&onMain()&&enabled())try{
            Object owner=c.getThisObject(),arg=c.getArgs().get(0);
            Object tag=arg instanceof View?((View)arg).getTag():null;
            if(owner!=null&&fragmentMode.getInt(owner)==VIDEO_MODE&&indexTagRatio.getDeclaringClass().isInstance(tag)){
                Object value=indexTagRatio.get(tag);
                if(value instanceof Float)entry=new Entry(owner,indexAnimator.get(owner),indexAnimator,(Float)value,4,true);
            }
        }catch(Throwable t){info("V10_INDEX_SKIP "+t.getClass().getSimpleName());}
        return enter(c,entry);
    }
    private Object toggleEntry(XposedInterface.Chain c)throws Throwable{
        Entry entry=null;
        if(toggleReady&&onMain()&&enabled())try{
            Object owner=c.getThisObject();
            float target=(Float)c.getArgs().get(0);
            int action=(Integer)c.getArgs().get(1);
            if(owner!=null&&fragmentMode.getInt(owner)==VIDEO_MODE&&(action==0||action==25))
                entry=new Entry(owner,toggleAnimator.get(owner),toggleAnimator,target,action,false);
        }catch(Throwable t){info("V10_TOGGLE_SKIP "+t.getClass().getSimpleName());}
        return enter(c,entry);
    }
    private Object enter(XposedInterface.Chain c,Entry e)throws Throwable{
        Entry old=constructing.get();
        if(e==null)constructing.remove();else constructing.set(e);
        try{return c.proceed();}
        finally{if(old==null)constructing.remove();else constructing.set(old);}
    }
    private Object configurePreset(XposedInterface.Chain c)throws Throwable{
        // Xiaomi's own duration-scale configuration must run, exactly once.
        Object result=c.proceed();
        Entry e=constructing.get();
        if(e==null||!configReady||!onMain()||!enabled())return result;
        try{
            Object arg=c.getArgs().get(0);
            if(!(arg instanceof ValueAnimator)||arg==e.oldAnimator||e.field.get(e.owner)!=arg)return result;
            if(fragmentMode.getInt(e.owner)!=VIDEO_MODE)return result;
            ValueAnimator a=(ValueAnimator)arg;
            if(a.isRunning()||nativeRuns.containsKey(a))return result;
            long stock=a.getDuration();
            TimeInterpolator original=a.getInterpolator();
            boolean applied=false;
            int ms=duration();
            // Non-numbered targets keep the native curve, but still avoid
            // legacy replay. No change to spline values or camera requests.
            if(knownPreset(e.target))try{
                a.setDuration(ms);
                a.setInterpolator(ZoomMath::presetEaseOut);
                applied=true;
            }catch(Throwable failure){
                try{a.setDuration(stock);}catch(Throwable ignored){}
                try{a.setInterpolator(original);}catch(Throwable ignored){}
                info("V10_ANIMATOR_SKIP "+failure.getClass().getSimpleName());
            }
            stopManualRamps();
            NativeRun run=new NativeRun(++sequence,e,(int)Math.min(Integer.MAX_VALUE,Math.max(0,a.getDuration())),applied);
            nativeRuns.put(a,run);
            info("V10_NATIVE id="+run.id+" source="+run.source+" target="+run.target+" action="+run.action+" stock="+stock+" duration="+run.duration+" curve="+(applied?"cubic-ease-out":"stock")+" applied="+applied);
        }catch(Throwable t){info("V10_CONFIG_SKIP "+t.getClass().getSimpleName());}
        return result;
    }
    // Observation only: NEVER prevent, defer or manually invoke a stock
    // animator callback. Even a callback we cannot associate bypasses replay.
    private Object nativeCallback(XposedInterface.Chain c,int terminal)throws Throwable{
        if(!onMain())return c.proceed();
        NativeRun run=null;
        ValueAnimator a=null;
        Object arg=c.getArgs().get(0);
        if(arg instanceof ValueAnimator){a=(ValueAnimator)arg;run=nativeRuns.get(a);}
        int oldDepth=nativeDepth.get();
        NativeRun old=nativeRun.get();
        nativeDepth.set(oldDepth+1);
        if(run==null)nativeRun.remove();else nativeRun.set(run);
        if(enabled())stopManualRamps();
        try{return c.proceed();}
        finally{
            if(oldDepth==0)nativeDepth.remove();else nativeDepth.set(oldDepth);
            if(old==null)nativeRun.remove();else nativeRun.set(old);
            if(terminal!=0&&run!=null){
                nativeRuns.remove(a);
                info((terminal==1?"V10_DONE":"V10_CANCEL")+" id="+run.id+" source="+run.source+
                    " target="+run.target+" requested="+run.lastRequested+" actual="+run.lastActual+
                    " frames="+run.frames+" requestedReversals="+run.requestedReversals+
                    " actualReversals="+run.actualReversals+" rejected="+run.rejected+
                    " elapsed="+(SystemClock.uptimeMillis()-run.began));
            }
        }
    }
    private boolean hasNativeRun(){
        // Lifecycle callbacks normally remove entries. This bound also handles
        // a UI which detached its listeners without notifying the module.
        long now=SystemClock.uptimeMillis();
        nativeRuns.entrySet().removeIf(e->now-e.getValue().began>e.getValue().duration+1000L);
        return !nativeRuns.isEmpty();
    }
    private void stopManualRamps(){
        if(!manualRamps.isEmpty()){
            for(ManualRamp r:manualRamps.values())r.cancel();
            manualRamps.clear();
        }
        nativeUntil.clear();
    }
    private Object nativeRequest(XposedInterface.Chain c,Object manager,NativeRun run)throws Throwable{
        if(run==null)return c.proceed();
        float requested=(Float)c.getArgs().get(0);
        int action=(Integer)c.getArgs().get(1);
        if(action!=run.action)return c.proceed();
        float before=readRatio(manager);
        Object result=c.proceed(); // actual native return, not fabricated acceptance
        float actual=readRatio(manager);
        try{
            if(run.direction==0&&Float.isFinite(before))run.direction=Float.compare(run.target,before);
            if(run.direction!=0){
                if(Float.isFinite(run.lastRequested)&&(requested-run.lastRequested)*run.direction<-EPS)run.requestedReversals++;
                if(Float.isFinite(run.lastActual)&&Float.isFinite(actual)&&(actual-run.lastActual)*run.direction<-EPS)run.actualReversals++;
            }
            run.lastRequested=requested;run.lastActual=actual;run.frames++;
            if(Boolean.FALSE.equals(result))run.rejected++;
            long elapsed=SystemClock.uptimeMillis()-run.began;
            if(run.frames==1||elapsed>=run.nextSample*(long)Math.max(1,run.duration/4)){
                info("V10_STEP id="+run.id+" elapsed="+elapsed+" requested="+requested+" actual="+actual+" accepted="+result);
                run.nextSample=(int)(elapsed/Math.max(1,run.duration/4))+1;
            }
        }catch(Throwable ignored){}
        return result;
    }

    // The manual input path is intentionally the v0.9 legacy interpolation,
    // independent of native preset scheduling and with no source-owned ramp.
    private Object onZoom(XposedInterface.Chain c)throws Throwable{
        if(Boolean.TRUE.equals(replay.get()))return c.proceed();
        Object manager=c.getThisObject();
        if(manager==null||videoManager==null||!videoManager.isInstance(manager))return c.proceed();
        if(!onMain()){foreignGeneration.incrementAndGet();return c.proceed();}
        if(!enabled()||!alive(manager)){
            ManualRamp old=manualRamps.remove(manager);if(old!=null)old.cancel();nativeUntil.remove(manager);
            return c.proceed();
        }
        int action=(Integer)c.getArgs().get(1);
        // Action 4 is the verified numbered strip. Native lifecycle and other
        // inputs while a preset is active remain Xiaomi-owned. Manual gestures
        // during a preset may supersede it through the original camera logic.
        if(nativeDepth.get()>0||constructing.get()!=null||action==4||hasNativeRun()||(!toggleReady&&(action==0||action==25))){
            stopManualRamps();
            return nativeRequest(c,manager,nativeRun.get());
        }
        ManualRamp previous=manualRamps.get(manager);
        try{
            float requested=(Float)c.getArgs().get(0);
            Float target=safeTarget(manager,requested);
            float now=readRatio(manager);
            boolean preset=ZoomMath.isPreset(requested);
            long clock=SystemClock.uptimeMillis();
            boolean live=previous!=null&&!previous.cancelled&&previous.generation==foreignGeneration.get();
            if(live&&previous.preset&&preset&&target!=null&&Math.abs(previous.target-target)<=EPS&&previous.action==action)return Boolean.TRUE;
            Long until=nativeUntil.get(manager);
            if((live&&previous.preset&&!preset)||(until!=null&&clock<until)){
                if(previous!=null){previous.cancel();manualRamps.remove(manager);}
                nativeUntil.put(manager,clock+120L);
            }else{
                nativeUntil.remove(manager);
                if(previous!=null){previous.cancel();manualRamps.remove(manager);}
                if(target!=null&&Float.isFinite(now)&&now>0&&Math.abs(target-now)>EPS){
                    ManualRamp r=new ManualRamp(manager,now,target,action,duration(),preset);
                    manualRamps.put(manager,r);
                    boolean queued=preset?main.postDelayed(r,FRAME_MS):main.post(r);
                    if(queued){
                        if(manualLogs++<30)info("V10_MANUAL from="+now+" to="+target+" action="+action+" duration="+r.duration);
                        return Boolean.TRUE;
                    }
                    manualRamps.remove(manager);
                }
            }
        }catch(Throwable t){
            if(previous!=null){previous.cancel();manualRamps.remove(manager);}
            info("V10_MANUAL_SKIP "+t.getClass().getSimpleName());
        }
        return c.proceed();
    }
    private final class ManualRamp implements Runnable{
        final WeakReference<Object> manager;
        final float start,target;
        final int action,duration,generation=foreignGeneration.get();
        final boolean preset;
        final long began=SystemClock.uptimeMillis();
        boolean cancelled;
        ManualRamp(Object m,float from,float to,int action,int duration,boolean preset){
            manager=new WeakReference<>(m);start=from;target=to;this.action=action;this.duration=duration;this.preset=preset;
        }
        void cancel(){cancelled=true;main.removeCallbacks(this);}
        @Override public void run(){
            Object m=manager.get();
            if(cancelled||m==null||manualRamps.get(m)!=this)return;
            if(generation!=foreignGeneration.get()||!enabled()||!alive(m)||hasNativeRun()){
                manualRamps.remove(m);return;
            }
            float progress=Math.min(1f,(SystemClock.uptimeMillis()-began)/(float)duration);
            try{
                float value=preset?ZoomMath.interpolatePreset(start,target,progress):ZoomMath.interpolate(start,target,progress);
                Float safe=safeTarget(m,value);
                if(safe==null){manualRamps.remove(m);return;}
                boolean send=true;
                if(preset){
                    float actual=readRatio(m);
                    if(!Float.isFinite(actual)||actual<=0||actual<Math.min(start,target)-EPS||actual>Math.max(start,target)+EPS){
                        manualRamps.remove(m);return;
                    }
                    send=target>=start?safe>actual:safe<actual;
                }
                if(send){replay.set(true);setter.invoke(m,safe,action);}
                if(progress<1f&&main.postDelayed(this,FRAME_MS))return;
            }catch(Throwable t){info("V10_MANUAL_FAIL "+t.getClass().getSimpleName());}
            finally{replay.remove();}
            if(manualRamps.get(m)==this)manualRamps.remove(m);
        }
    }

    private boolean onMain(){return Looper.myLooper()==Looper.getMainLooper();}
    private boolean knownPreset(float target){
        if(!Float.isFinite(target))return false;
        for(float p:new float[]{.6f,1f,2f,5f,10f})if(Math.abs(p-target)<=Math.max(.035f,p*.015f))return true;
        return false;
    }
    private boolean enabled(){try{return prefs!=null&&prefs.getBoolean("enabled_replay_v7",false);}catch(Throwable t){return false;}}
    private int duration(){try{return ZoomMath.duration(prefs.getInt("duration_replay_v7",300));}catch(Throwable t){return 300;}}
    private float readRatio(Object manager){try{return (Float)getter.invoke(manager);}catch(Throwable t){return Float.NaN;}}
    private boolean alive(Object manager){
        try{Object raw=managerOwner.get(manager);Object owner=((WeakReference<?>)raw).get();
            return owner!=null&&Boolean.TRUE.equals(isAlive.invoke(owner));}
        catch(Throwable t){return false;}
    }
    private Float safeTarget(Object manager,float target)throws Exception{
        if(!Float.isFinite(target))return null;
        Object raw=rangeGetter.invoke(manager);
        if(!(raw instanceof Range))return null;
        Range<?> range=(Range<?>)raw;
        if(!(range.getLower() instanceof Float)||!(range.getUpper() instanceof Float))return null;
        float lo=(Float)range.getLower(),hi=(Float)range.getUpper();
        if(!Float.isFinite(lo)||!Float.isFinite(hi)||lo<=0||hi<lo)return null;
        return ZoomMath.clamp(target,lo,hi);
    }
    private Field checkedField(Class<?> c,String name,Class<?> type)throws Exception{
        Field f=c.getDeclaredField(name);if(f.getType()!=type)throw new IllegalStateException("field "+name);
        f.setAccessible(true);return f;
    }
    private Method checkedMethod(Class<?> c,String name,Class<?> ret,Class<?>...args)throws Exception{
        Method m=c.getDeclaredMethod(name,args);if(m.getReturnType()!=ret)throw new IllegalStateException("method "+name);
        m.setAccessible(true);return m;
    }
    private void info(String message){
        try{Log.w(TAG,message);}catch(Throwable ignored){}
        try{log(Log.WARN,TAG,message);}catch(Throwable ignored){}
    }
}
