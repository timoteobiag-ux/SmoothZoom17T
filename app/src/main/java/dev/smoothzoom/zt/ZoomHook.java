package dev.smoothzoom.zt;

import android.animation.Animator;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.content.SharedPreferences;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.graphics.Rect;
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
import java.util.concurrent.atomic.AtomicLong;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * Independently authored module for Camera 6.7.000480.0.
 * Presets: change the camera's own animator before start; never replay its
 * frames, replace its listeners, defer its end callback or force lens switches.
 * For matching video preset starts only, neutralize Xiaomi's positive fixed
 * SAT target hint using the same zero value its end/cancel callbacks write.
 * Keep all native intermediate requests, ratio conversion and cleanup intact.
 * Read-only diagnostics distinguish manager, request and capture-result data.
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
    private final ThreadLocal<NativeRun> presetStarting=new ThreadLocal<>();
    private final ThreadLocal<NativeRun> hintWriting=new ThreadLocal<>();
    // Worker/capture callbacks can only READ this short-lived trace (no camera state writes).
    private volatile Trace trace;
    // All maps below are confined to the camera's main thread.
    private final WeakHashMap<ValueAnimator,NativeRun> nativeRuns=new WeakHashMap<>();
    private final WeakHashMap<Object,ManualRamp> manualRamps=new WeakHashMap<>();
    private final WeakHashMap<Object,Long> nativeUntil=new WeakHashMap<>();
    private final AtomicInteger foreignGeneration=new AtomicInteger();

    private Handler main;
    private SharedPreferences prefs;
    private Method setter,getter,rangeGetter,isAlive,indexStartRatio;
    private Field toggleStartRatio, forwardSpline, inverseSpline;
    private Method splineAt;
    private boolean perceptualReady;
    private Field managerOwner,fragmentMode,indexAnimator,toggleAnimator,indexTagRatio;
    private Class<?> videoManager;
    private boolean installed,managerReady,configReady,indexReady,toggleReady;
    private boolean hintHookReady,indexHintReady,toggleHintReady;
    private boolean requestTraceReady,resultTraceReady,targetTraceReady;
    private int sequence,manualLogs;
    private String process="";

    private static final class Entry {
        final Object owner,oldAnimator;
        final Field field;
        final float target;
        final int action;
        final boolean index;
        ValueAnimator factoryAnimator;
        float factoryFrom=Float.NaN,factoryTo=Float.NaN;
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
        boolean hintCleared;
        final boolean bypass;
        float lastRequested=Float.NaN,lastActual=Float.NaN;
        int direction,frames,requestedReversals,actualReversals,rejected,nextSample;
        NativeRun(int id,Entry e,int duration,boolean modified,boolean bypass){
            this.id=id;this.action=e.action;this.target=e.target;this.duration=duration;
            this.source=e.index?"INDEX":"TOGGLE";this.modified=modified;this.bypass=bypass;
        }
    }

    private static final class Trace {
        final int id;
        final long started,expires;
        final AtomicLong targetLog=new AtomicLong(Long.MIN_VALUE/2);
        final AtomicLong requestLog=new AtomicLong(Long.MIN_VALUE/2);
        final AtomicLong resultLog=new AtomicLong(Long.MIN_VALUE/2);
        Trace(NativeRun r){
            id=r.id;started=SystemClock.uptimeMillis();expires=started+r.duration+1000L;
        }
        boolean sample(AtomicLong clock,long now,long interval){
            long old=clock.get();
            return now-old>=interval&&clock.compareAndSet(old,now);
        }
    }

    @Override public void onModuleLoaded(ModuleLoadedParam p){process=p.getProcessName();}
    @Override public void onPackageReady(PackageReadyParam p){
        if(installed||!CAMERA.equals(p.getPackageName())||!CAMERA.equals(process)||!p.isFirstPackage())return;
        installed=true;
        main=new Handler(Looper.getMainLooper());
        ClassLoader loader=p.getClassLoader();
        try{prefs=getRemotePreferences("settings");}catch(Throwable t){info("V11_SETTINGS_UNAVAILABLE");}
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
        }catch(Throwable t){info("V11_MANAGER_UNAVAILABLE "+t.getClass().getSimpleName());}
        if(managerReady)try{
            Class<?> base=Class.forName("com.android.camera.fragment.h",false,loader);
            fragmentMode=checkedField(base,"mCurrentMode",int.class);
            Method configure=checkedMethod(Class.forName("B0.d",false,loader),"i",void.class,ValueAnimator.class);
            hook(configure).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::configurePreset);
            configReady=true;
            // This getter is the same zoom value read by P4.d.Js before constructing
            // its native animator. Optional: missing symbols leave fixed timing intact.
            try{indexStartRatio=checkedMethod(Class.forName("com.android.camera.data.data.j",false,loader),"O",float.class,int.class);
                if(!java.lang.reflect.Modifier.isStatic(indexStartRatio.getModifiers()))indexStartRatio=null;
            }catch(Throwable ignored){indexStartRatio=null;}
        }catch(Throwable t){info("V11_CONFIG_UNAVAILABLE "+t.getClass().getSimpleName());}
        if(configReady){
            try{installIndex(loader);}catch(Throwable t){info("V11_INDEX_UNAVAILABLE "+t.getClass().getSimpleName());}
            try{installToggle(loader);}catch(Throwable t){info("V11_TOGGLE_UNAVAILABLE "+t.getClass().getSimpleName());}
        }
        // Safety: if the numbered path cannot be fully identified, don't install
        // the legacy manager replay on a changed/unverified camera build.
        if(indexReady&&managerReady)try{
            hook(setter).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::onZoom);
        }catch(Throwable t){info("V11_MANUAL_UNAVAILABLE "+t.getClass().getSimpleName());}
        // The target preference is shared with other camera modes. Only a
        // recognized start consumer may authorize replacing its positive value.
        if(indexReady&&managerReady)installTargetHint(loader);
        if(indexReady&&managerReady)installDiagnostics(loader);
        if(indexReady&&managerReady)installPerceptual(loader);
        info("V11_READY enabled="+enabled()+" duration="+duration()+" indexHooks="+indexReady+" toggleHooks="+toggleReady+" curve=v14-configurable perceptualMapper="+perceptualReady+" directPreset="+directPreset()+" indexHint="+indexHintReady+" toggleHint="+toggleHintReady+" targetTrace="+targetTraceReady+" requestTrace="+requestTraceReady+" resultTrace="+resultTraceReady);
    }
    private void installPerceptual(ClassLoader loader){
        try{
            Class<?> factory=Class.forName("nt.i",false,loader),spline=Class.forName("ot.T$a",false,loader);
            Method create=checkedMethod(factory,"n",ValueAnimator.class,float.class,float.class);
            forwardSpline=checkedField(factory,"e",spline);
            inverseSpline=checkedField(factory,"f",spline);
            splineAt=checkedMethod(spline,"b",float.class,float.class);
            if(!java.lang.reflect.Modifier.isStatic(create.getModifiers())||
                !java.lang.reflect.Modifier.isStatic(forwardSpline.getModifiers())||
                !java.lang.reflect.Modifier.isStatic(inverseSpline.getModifiers())||
                java.lang.reflect.Modifier.isStatic(splineAt.getModifiers()))throw new IllegalStateException("spline signature");
            hook(create).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::captureFactory);
            perceptualReady=true;
        }catch(Throwable t){info("V14_MAPPER_UNAVAILABLE "+t.getClass().getSimpleName());}
    }
    private Object captureFactory(XposedInterface.Chain c)throws Throwable{
        // Observe only; stock constructor, values and listeners remain untouched.
        Object result=c.proceed();
        Entry e=constructing.get();
        if(e!=null&&onMain()&&result instanceof ValueAnimator)try{
            float from=(Float)c.getArgs().get(0),to=(Float)c.getArgs().get(1);
            e.factoryAnimator=(ValueAnimator)result;e.factoryFrom=from;e.factoryTo=to;
        }catch(Throwable ignored){}
        return result;
    }
    private boolean matchingFactory(Entry e,ValueAnimator a){
        return e.factoryAnimator==a&&PresetRamp.validStart(e.factoryFrom,e.factoryTo)&&
            Math.abs(e.factoryTo-e.target)<=Math.max(.035f,e.target*.015f);
    }
    private PresetRamp.LogMapper perceptualMapper(Entry e,ValueAnimator a){
        if(!perceptualReady||!matchingFactory(e,a))return null;
        try{
            Object forward=forwardSpline.get(null),inverse=inverseSpline.get(null);
            float start=(Float)splineAt.invoke(forward,e.factoryFrom),end=(Float)splineAt.invoke(forward,e.factoryTo);
            if(!Float.isFinite(start)||!Float.isFinite(end)||start==end)return null;
            float[] samples=new float[129];
            for(int i=0;i<samples.length;i++){
                float fraction=i/(float)(samples.length-1);
                float mapped=i==samples.length-1?end:start+(end-start)*fraction;
                samples[i]=(Float)splineAt.invoke(inverse,mapped);
            }
            return PresetRamp.LogMapper.build(e.factoryFrom,e.factoryTo,samples);
        }catch(Throwable ignored){return null;}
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
        // P4.J.tt constructs the animator from its raw current zoom field l.
        try{toggleStartRatio=checkedField(owner,"l",float.class);}catch(Throwable ignored){toggleStartRatio=null;}
    }
    private void installTargetHint(ClassLoader loader){
        try{
            Method pref=checkedMethod(Class.forName("com.android.camera.data.data.m",false,loader),
                "c1",void.class,float.class);
            hook(pref).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(this::targetPreference);
            hintHookReady=true;
        }catch(Throwable t){info("V11_HINT_UNAVAILABLE "+t.getClass().getSimpleName());return;}
        try{
            installHintStart(loader,"P4.c","P4.b",true);
            indexHintReady=true;
        }catch(Throwable t){info("V11_INDEX_HINT_UNAVAILABLE "+t.getClass().getSimpleName());}
        if(toggleReady)try{
            installHintStart(loader,"P4.J$e","P4.D",false);
            toggleHintReady=true;
        }catch(Throwable t){info("V11_TOGGLE_HINT_UNAVAILABLE "+t.getClass().getSimpleName());}
    }
    private void installHintStart(ClassLoader loader,String listener,String consumer,boolean index)throws Exception{
        Method start=checkedMethod(Class.forName(listener,false,loader),"onAnimationStart",void.class,Animator.class);
        Class<?> type=Class.forName(consumer,false,loader);
        Field target=checkedField(type,"a",float.class);
        Method accept=checkedMethod(type,"accept",void.class,Object.class);
        hook(start).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->nativeStart(c,index));
        hook(accept).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(c->targetConsumer(c,index,target));
    }
    private Object nativeStart(XposedInterface.Chain c,boolean index)throws Throwable{
        NativeRun r=null;
        if(onMain()&&enabled()){
            Object a=c.getArgs().get(0);
            if(a instanceof ValueAnimator)r=nativeRuns.get(a);
        }
        if(r==null||!r.modified||index!=r.source.equals("INDEX"))return c.proceed();
        NativeRun old=presetStarting.get();
        presetStarting.set(r);
        trace=new Trace(r);
        try{return c.proceed();}
        finally{if(old==null)presetStarting.remove();else presetStarting.set(old);}
    }
    private Object targetConsumer(XposedInterface.Chain c,boolean index,Field target)throws Throwable{
        NativeRun r=presetStarting.get();
        boolean eligible=false;
        try{
            Object manager=c.getArgs().get(0);
            eligible=r!=null&&r.modified&&onMain()&&enabled()&&hintHookReady
                &&(index?indexHintReady:toggleHintReady)&&index==r.source.equals("INDEX")
                &&videoManager.isInstance(manager)&&alive(manager)
                &&Math.abs(target.getFloat(c.getThisObject())-r.target)<=EPS;
        }catch(Throwable ignored){}
        if(!eligible)return c.proceed();
        NativeRun old=hintWriting.get();
        hintWriting.set(r);
        try{return c.proceed();}
        finally{if(old==null)hintWriting.remove();else hintWriting.set(old);}
    }
    private Object targetPreference(XposedInterface.Chain c)throws Throwable{
        NativeRun r=hintWriting.get();
        Object arg=c.getArgs().get(0);
        if(r==null||!onMain()||!(arg instanceof Float))return c.proceed();
        float mapped=(Float)arg;
        // Stock uses 0 in its own cancel/end path. Do NOT set the actual
        // zoom ratio to zero, skip a lifecycle callback, or write any vendor
        // key directly. Let stock code send the neutral hint to the HAL.
        if(!Float.isFinite(mapped)||mapped<=0)return c.proceed();
        if(!r.bypass||!enabled()||!directPreset()){
            info("V11_TARGET_HINT id="+r.id+" mapped="+mapped+" forwarded="+mapped+" direct=false");
            return c.proceed();
        }
        Object result=c.proceed(new Object[]{0f});
        r.hintCleared=true;
        info("V11_TARGET_HINT id="+r.id+" mapped="+mapped+" forwarded=0.0 direct=true");
        return result;
    }

    private Trace currentTrace(){
        Trace t=trace;
        return t!=null&&SystemClock.uptimeMillis()<=t.expires?t:null;
    }
    private void installDiagnostics(ClassLoader loader){
        // Exact symbols verified in the supplied 17T Camera APK. Each hook is
        // optional and purely observational; failure never alters requests.
        try{
            Class<?> builder=Class.forName("u9.e0",false,loader);
            Class<?> caps=Class.forName("u9.b",false,loader);
            Class<?> configs=Class.forName("u9.b0",false,loader);
            Field target=checkedField(configs,"J2",float.class);
            Field ratio=checkedField(configs,"d0",float.class);
            Method supports=checkedMethod(caps,"O0",boolean.class,String.class);
            Method applyTarget=checkedMethod(builder,"Z0",void.class,CaptureRequest.Builder.class,caps,configs);
            Method applyRatio=checkedMethod(builder,"q1",void.class,CaptureRequest.Builder.class,caps,configs);
            hook(applyTarget).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->{
                Object result=c.proceed();
                Trace t=currentTrace();long now=SystemClock.uptimeMillis();
                if(t!=null&&t.sample(t.targetLog,now,100))try{
                    Object cf=c.getArgs().get(2),cap=c.getArgs().get(1);
                    if(cf!=null&&cap!=null)info("V11_TARGET_APPLY id="+t.id+" elapsed="+(now-t.started)
                        +" configHint="+target.getFloat(cf)+" supported="+supports.invoke(cap,"xiaomi.sat.targetzoom"));
                }catch(Throwable ignored){}
                return result;
            });
            targetTraceReady=true;
            hook(applyRatio).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->{
                Object result=c.proceed();
                Trace t=currentTrace();long now=SystemClock.uptimeMillis();
                if(t!=null&&t.sample(t.requestLog,now,75))try{
                    Object cf=c.getArgs().get(2);
                    CaptureRequest.Builder b=(CaptureRequest.Builder)c.getArgs().get(0);
                    if(cf!=null&&b!=null)info("V11_REQUEST id="+t.id+" elapsed="+(now-t.started)
                        +" deviceConfig="+ratio.getFloat(cf)+" configuredHint="+target.getFloat(cf)
                        +" builderRatio="+b.get(CaptureRequest.CONTROL_ZOOM_RATIO)
                        +" crop="+cropSize(b.get(CaptureRequest.SCALER_CROP_REGION)));
                }catch(Throwable ignored){}
                return result;
            });
            requestTraceReady=true;
        }catch(Throwable t){info("V11_REQUEST_TRACE_UNAVAILABLE "+t.getClass().getSimpleName());}
        try{
            Class<?> callback=Class.forName("u9.r0$k",false,loader);
            Method completed=checkedMethod(callback,"onCaptureCompleted",void.class,
                CameraCaptureSession.class,CaptureRequest.class,TotalCaptureResult.class);
            hook(completed).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->{
                Trace t=currentTrace();long now=SystemClock.uptimeMillis();
                if(t!=null&&t.sample(t.resultLog,now,75))try{
                    CaptureRequest request=(CaptureRequest)c.getArgs().get(1);
                    TotalCaptureResult result=(TotalCaptureResult)c.getArgs().get(2);
                    if(request!=null&&result!=null)info("V11_RESULT id="+t.id+" elapsed="+(now-t.started)
                        +" frame="+result.getFrameNumber()+" requestRatio="+request.get(CaptureRequest.CONTROL_ZOOM_RATIO)
                        +" resultRatio="+result.get(CaptureResult.CONTROL_ZOOM_RATIO)
                        +" crop="+cropSize(result.get(CaptureResult.SCALER_CROP_REGION)));
                }catch(Throwable ignored){}
                return c.proceed();
            });
            resultTraceReady=true;
        }catch(Throwable t){info("V11_RESULT_TRACE_UNAVAILABLE "+t.getClass().getSimpleName());}
    }
    private static String cropSize(Rect r){return r==null?"null":r.width()+"x"+r.height();}

    private Object indexEntry(XposedInterface.Chain c)throws Throwable{
        Entry entry=null;
        if(indexReady&&onMain()&&enabled())try{
            Object owner=c.getThisObject(),arg=c.getArgs().get(0);
            Object tag=arg instanceof View?((View)arg).getTag():null;
            if(owner!=null&&fragmentMode.getInt(owner)==VIDEO_MODE&&indexTagRatio.getDeclaringClass().isInstance(tag)){
                Object value=indexTagRatio.get(tag);
                if(value instanceof Float)entry=new Entry(owner,indexAnimator.get(owner),indexAnimator,(Float)value,4,true);
            }
        }catch(Throwable t){info("V11_INDEX_SKIP "+t.getClass().getSimpleName());}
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
        }catch(Throwable t){info("V11_TOGGLE_SKIP "+t.getClass().getSimpleName());}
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
            PresetRamp.Curve ramp=PresetRamp.Curve.defaults();
            float from=Float.NaN;
            boolean adaptive=false,separate=false;
            PresetRamp.LogMapper mapper=null;
            // V13 preferences are consulted exclusively in this verified video preset
            // animator construction. ManualRamp retains the original duration and math.
            // Missing preferences or camera symbols fall back to the proven defaults.
            if(knownPreset(e.target)){
                adaptive=advancedFlag(PresetRamp.ADAPTIVE);
                separate=advancedFlag(PresetRamp.SEPARATE);
                if(adaptive||separate)from=readPresetStart(e);
                PresetRamp.Curve in=readCurve(PresetRamp.IN),out=readCurve(PresetRamp.OUT);
                ramp=PresetRamp.choose(in,out,separate,from,e.target);
                // Preserve v13 selection/timing for legacy-only settings. Prefer the
                // actual stock animator start when either active profile is perceptual.
                if((in.perceptual()||(separate&&out.perceptual()))&&matchingFactory(e,a)){
                    from=e.factoryFrom;
                    ramp=PresetRamp.choose(in,out,separate,from,e.target);
                }
                if(ramp.perceptual())mapper=perceptualMapper(e,a);
                ms=PresetRamp.timing(ms,adaptive,from,e.target);
            }
            // Non-numbered targets keep the native curve, but still avoid
            // legacy replay. No change to spline values or camera requests.
            if(knownPreset(e.target))try{
                a.setDuration(ms);
                final PresetRamp.Curve selected=ramp;
                final PresetRamp.LogMapper mapped=mapper;
                a.setInterpolator(mapped==null?selected::evaluate:t->mapped.position(selected.evaluate(t)));
                applied=true;
            }catch(Throwable failure){
                try{a.setDuration(stock);}catch(Throwable ignored){}
                try{a.setInterpolator(original);}catch(Throwable ignored){}
                info("V11_ANIMATOR_SKIP "+failure.getClass().getSimpleName());
            }
            stopManualRamps();
            NativeRun run=new NativeRun(++sequence,e,(int)Math.min(Integer.MAX_VALUE,Math.max(0,a.getDuration())),applied,directPreset());
            nativeRuns.put(a,run);
            if(applied)info("V14_PRESET id="+run.id+" source="+run.source+" from="+from+" target="+run.target+" rangeAdaptive="+(adaptive&&PresetRamp.validStart(from,e.target))+" curve="+ramp.key()+" mapping="+(mapper!=null?"log-native":ramp.perceptual()?"normalized-fallback":"legacy")+" duration="+run.duration);
            info("V11_NATIVE id="+run.id+" source="+run.source+" target="+run.target+" action="+run.action+" stock="+stock+" duration="+run.duration+" curve="+(applied?ramp.key():"stock")+" applied="+applied+" direct="+run.bypass);
        }catch(Throwable t){info("V11_CONFIG_SKIP "+t.getClass().getSimpleName());}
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
                info((terminal==1?"V11_DONE":"V11_CANCEL")+" id="+run.id+" source="+run.source+
                    " target="+run.target+" requested="+run.lastRequested+" manager="+run.lastActual+
                    " frames="+run.frames+" requestedReversals="+run.requestedReversals+
                    " managerReversals="+run.actualReversals+" rejected="+run.rejected+" hintCleared="+run.hintCleared+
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
                info("V11_STEP id="+run.id+" elapsed="+elapsed+" requested="+requested+" manager="+actual+" accepted="+result);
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
                        if(manualLogs++<30)info("V11_MANUAL from="+now+" to="+target+" action="+action+" duration="+r.duration);
                        return Boolean.TRUE;
                    }
                    manualRamps.remove(manager);
                }
            }
        }catch(Throwable t){
            if(previous!=null){previous.cancel();manualRamps.remove(manager);}
            info("V11_MANUAL_SKIP "+t.getClass().getSimpleName());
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
            }catch(Throwable t){info("V11_MANUAL_FAIL "+t.getClass().getSimpleName());}
            finally{replay.remove();}
            if(manualRamps.get(m)==this)manualRamps.remove(m);
        }
    }

    private float readPresetStart(Entry e){
        try{
            float result=e.index?(indexStartRatio==null?Float.NaN:((Float)indexStartRatio.invoke(null,VIDEO_MODE))):
                (toggleStartRatio==null?Float.NaN:toggleStartRatio.getFloat(e.owner));
            return Float.isFinite(result)&&result>0f?result:Float.NaN;
        }catch(Throwable ignored){return Float.NaN;}
    }
    private boolean advancedFlag(String key){try{return prefs!=null&&prefs.getBoolean(key,false);}catch(Throwable ignored){return false;}}
    private PresetRamp.Curve readCurve(String prefix){
        try{if(prefs!=null)return new PresetRamp.Curve(prefs.getInt(prefix+"profile",PresetRamp.CINEMATIC),prefs.getInt(prefix+"x1",333),prefs.getInt(prefix+"y1",1000),prefs.getInt(prefix+"x2",667),prefs.getInt(prefix+"y2",1000));}
        catch(Throwable ignored){}
        return PresetRamp.Curve.defaults();
    }
    private boolean onMain(){return Looper.myLooper()==Looper.getMainLooper();}
    private boolean knownPreset(float target){
        if(!Float.isFinite(target))return false;
        for(float p:new float[]{.6f,1f,2f,5f,10f})if(Math.abs(p-target)<=Math.max(.035f,p*.015f))return true;
        return false;
    }
    private boolean enabled(){try{return prefs!=null&&prefs.getBoolean("enabled_replay_v7",false);}catch(Throwable t){return false;}}
    private boolean directPreset(){try{return prefs!=null&&prefs.getBoolean("direct_preset_v11",true);}catch(Throwable t){return false;}}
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
