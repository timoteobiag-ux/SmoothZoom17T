package dev.smoothzoom.zt;

import android.animation.Animator;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.content.SharedPreferences;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.graphics.Rect;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.view.View;
import android.view.Choreographer;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.WeakHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * Independently authored module for Camera 6.7.000480.0.
 * Presets: change the camera's own animator before start; never replay its
 * frames, replace its listeners, defer its end callback or force lens switches.
 * For matching enabled preset starts only, neutralize Xiaomi's positive fixed
 * SAT target hint using the same zero value its end/cancel callbacks write.
 * Keep all native intermediate requests, ratio conversion and cleanup intact.
 * Read-only diagnostics distinguish manager, request and capture-result data.
 * Manual input: v15 follows the verified slider action using one frame-paced
 * latest-target tracker. Other actions keep the original camera path.
 */
public final class ZoomHook extends XposedModule {
    private static final String TAG="SmoothZoom17T", CAMERA="com.android.camera";
    private static final int VIDEO_MODE=162, PHOTO_MODE=163;
    private static final float EPS=.002f;
    private static final int SLIDER_ACTION=3; // observed continuous slider action on Camera 6.7.000480.0
    private static final long MANUAL_BACKOFF_MS=160L;

    private final ThreadLocal<Boolean> replay=ThreadLocal.withInitial(()->false);
    private final ThreadLocal<Entry> constructing=new ThreadLocal<>();
    private final ThreadLocal<Integer> nativeDepth=ThreadLocal.withInitial(()->0);
    private final ThreadLocal<NativeRun> nativeRun=new ThreadLocal<>();
    private final ThreadLocal<NativeRun> presetStarting=new ThreadLocal<>();
    private final ThreadLocal<NativeRun> hintWriting=new ThreadLocal<>();
    // Worker/capture callbacks can only READ this short-lived trace (no camera state writes).
    private volatile Trace trace;
    // All weak maps below are confined to the camera's main thread.
    private final WeakHashMap<ValueAnimator,NativeRun> nativeRuns=new WeakHashMap<>();
    private final WeakHashMap<Object,ManualFollow> manualRamps=new WeakHashMap<>();
    private final WeakHashMap<Object,Long> manualStockUntil=new WeakHashMap<>();
    private final AtomicInteger foreignGeneration=new AtomicInteger();

    private SharedPreferences prefs;
    private Method setter,getter,rangeGetter,isAlive,indexStartRatio;
    private Field toggleStartRatio, forwardSpline, inverseSpline;
    private Method splineAt;
    private boolean perceptualReady;
    private Field managerOwner,fragmentMode,indexAnimator,toggleAnimator,indexTagRatio;
    private Class<?> videoManager,photoManager,photoModule;
    private Method photoSetter,moduleIndex,moduleBusy,fragmentModule,moduleCameraManager,cameraCaps;
    private Field moduleZoomManager,characteristics;
    private boolean photoReady;
    // Motion state confined to main thread; result-derived timing hints are atomic.
    private RecentMotion recent;
    private final AtomicReferenceArray<LensObservation> observedLens=new AtomicReferenceArray<>(4);
    private static final class RecentMotion {
        final WeakReference<Object> owner;final int mode;final float actual,velocity;final long time;
        RecentMotion(NativeRun r){owner=r.owner;mode=r.mode;actual=r.lastActual;velocity=r.velocity;time=r.lastFrameAt;}
    }
    private static final class LensObservation {
        final float before,after;final long at;
        LensObservation(float before,float after,long at){this.before=before;this.after=after;this.at=at;}
    }
    private boolean installed,managerReady,configReady,indexReady,toggleReady,manualHookReady;
    private boolean hintHookReady,indexHintReady,toggleHintReady;
    private boolean requestTraceReady,resultTraceReady,targetTraceReady;
    private int sequence,manualLogs;
    private long lastManualFallbackLog=-10000L,lastPhotoSkip=-10000L;
    private String process="";

    private static final class Entry {
        final Object owner,oldAnimator;
        final Field field;
        final float target;
        final int action;
        final boolean index;
        int mode;
        ValueAnimator factoryAnimator;
        float factoryFrom=Float.NaN,factoryTo=Float.NaN;
        Entry(Object owner,Object oldAnimator,Field field,float target,int action,boolean index){
            this.owner=owner;this.oldAnimator=oldAnimator;this.field=field;
            this.target=target;this.action=action;this.index=index;
        }
    }
    private static final class NativeRun {
        final int id,action,duration,mode;
        final WeakReference<Object> owner;
        float velocity=Float.NaN;long lastFrameAt;
        final float target,from;
        final boolean learnLens;
        final long began=SystemClock.uptimeMillis();
        final String source;
        final boolean modified;
        boolean hintCleared;
        final boolean bypass;
        float lastRequested=Float.NaN,lastActual=Float.NaN;
        int direction,frames,requestedReversals,actualReversals,rejected,nextSample;
        int gapsOver50;long largestGap;
        NativeRun(int id,Entry e,int duration,boolean modified,boolean bypass,boolean learnLens){
            this.id=id;this.action=e.action;this.target=e.target;this.duration=duration;this.mode=e.mode;this.owner=new WeakReference<>(e.owner);this.from=e.factoryFrom;this.learnLens=learnLens;
            this.source=e.index?"INDEX":"TOGGLE";this.modified=modified;this.bypass=bypass;
        }
    }

    private static final class Trace {
        final int id,mode;
        final float target,from;
        final long learnUntil;volatile boolean learning;
        String physicalId;float physicalRatio=Float.NaN;long physicalAt;
        final long started,expires;
        final AtomicLong targetLog=new AtomicLong(Long.MIN_VALUE/2);
        final AtomicLong requestLog=new AtomicLong(Long.MIN_VALUE/2);
        final AtomicLong resultLog=new AtomicLong(Long.MIN_VALUE/2);
        Trace(NativeRun r){
            id=r.id;mode=r.mode;target=r.target;from=r.from;started=SystemClock.uptimeMillis();expires=started+r.duration+1000L;learnUntil=started+r.duration+100L;learning=r.learnLens;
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
        // manual following on a changed/unverified camera build.
        if(indexReady&&managerReady)try{
            hook(setter).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::onZoom);
            manualHookReady=true;
        }catch(Throwable t){info("V11_MANUAL_UNAVAILABLE "+t.getClass().getSimpleName());}
        // The target preference is shared with other camera modes. Only a
        // recognized start consumer may authorize replacing its positive value.
        if(indexReady&&managerReady)installPhoto(loader);
        if(indexReady&&managerReady)installTargetHint(loader);
        if(indexReady&&managerReady)installDiagnostics(loader);
        if(indexReady&&managerReady)installPerceptual(loader);
        info("V17_READY cinemaDuration="+cinemaDuration()+" lensGlide="+advancedFlag(CinematicMotion.LENS_GLIDE));
        info("V16_PHOTO_READY installed="+photoReady+" enabled="+photoEnabled());
        info("V16_MANUAL_READY installed="+manualHookReady+" smoothing="+manualSmooth()+" response="+manualResponse()+" sliderAction="+SLIDER_ACTION+" minInterval="+ManualTracking.MIN_INTERVAL_MS);
        info("V11_READY enabled="+enabled()+" duration="+duration()+" indexHooks="+indexReady+" toggleHooks="+toggleReady+" curve=v14-configurable perceptualMapper="+perceptualReady+" directPreset="+directPreset()+" indexHint="+indexHintReady+" toggleHint="+toggleHintReady+" targetTrace="+targetTraceReady+" requestTrace="+requestTraceReady+" resultTrace="+resultTraceReady);
    }
    private void installPhoto(ClassLoader loader){
        try{
            Class<?> base=Class.forName("r9.e",false,loader);
            photoManager=Class.forName("s9.s",false,loader);
            photoModule=Class.forName("com.android.camera.module.Camera2Module",false,loader);
            if(!base.isAssignableFrom(photoManager))throw new IllegalStateException("photo hierarchy");
            Class<?> module=Class.forName("com.android.camera.module.b0",false,loader);
            Class<?> owner=Class.forName("com.android.camera.module.w",false,loader);
            Class<?> cameraManager=Class.forName("t6.j",false,loader),caps=Class.forName("u9.b",false,loader);
            moduleIndex=checkedMethod(module,"getModuleIndex",int.class);
            moduleBusy=checkedMethod(module,"isDoingAction",boolean.class);
            moduleCameraManager=checkedMethod(owner,"getCameraManager",cameraManager);
            cameraCaps=checkedMethod(cameraManager,"b",caps);
            characteristics=checkedField(caps,"d",CameraCharacteristics.class);
            moduleZoomManager=checkedField(owner,"mZoomManager",Class.forName("q9.a",false,loader));
            fragmentModule=checkedMethod(Class.forName("com.android.camera.fragment.h",false,loader),"getBaseModule",Optional.class);
            photoSetter=checkedMethod(photoManager,"F0",boolean.class,float.class,int.class);
            // Photo overrides F0; the original override calls r9.e.F0. Hook it
            // exactly once (the base hook continues to accept only video).
            hook(photoSetter).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(this::onPhotoZoom);
            Method capture=checkedMethod(photoModule,"startNormalCapture",boolean.class,int.class);
            hook(capture).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(c->{
                if(onMain())stopPhotoManual();else foreignGeneration.incrementAndGet();
                return c.proceed();
            });
            photoReady=true;
        }catch(Throwable t){info("V16_PHOTO_UNAVAILABLE "+t.getClass().getSimpleName());}
    }
    private void stopPhotoManual(){
        Iterator<Map.Entry<Object,ManualFollow>> it=manualRamps.entrySet().iterator();
        while(it.hasNext()){
            Map.Entry<Object,ManualFollow> e=it.next();
            if(isPhotoManager(e.getKey())){e.getValue().cancel("photo_capture");it.remove();}
        }
    }
    private boolean isPhotoManager(Object m){return photoManager!=null&&photoManager.isInstance(m);}
    private boolean rearModule(Object owner){
        try{
            Object cm=moduleCameraManager.invoke(owner),cap=cameraCaps.invoke(cm);
            CameraCharacteristics cc=(CameraCharacteristics)characteristics.get(cap);
            return cc!=null&&Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK).equals(cc.get(CameraCharacteristics.LENS_FACING));
        }catch(Throwable ignored){return false;}
    }
    private boolean rearFragment(Object owner){
        try{return rearModule(((Optional<?>)fragmentModule.invoke(owner)).orElse(null));}catch(Throwable ignored){return false;}
    }
    private boolean photoSkip(String reason){
        long now=SystemClock.uptimeMillis();
        if(now-lastPhotoSkip>=1500L){lastPhotoSkip=now;info("V16_PHOTO_SKIP reason="+reason);}
        return false;
    }
    private boolean photoOwner(Object owner){
        if(!photoReady||!photoEnabled())return false;
        try{
            if(owner==null||!photoModule.isInstance(owner))return photoSkip("owner");
            if(!Integer.valueOf(PHOTO_MODE).equals(moduleIndex.invoke(owner)))return false;
            if(!Boolean.TRUE.equals(isAlive.invoke(owner)))return photoSkip("inactive");
            if(Boolean.TRUE.equals(moduleBusy.invoke(owner)))return photoSkip("capture_or_busy");
            return rearModule(owner)||photoSkip("rear_capability_unavailable");
        }catch(Throwable ignored){return photoSkip("guard_unavailable");}
    }
    private boolean photoEligible(Object manager){
        try{return isPhotoManager(manager)&&photoOwner(((WeakReference<?>)managerOwner.get(manager)).get());}
        catch(Throwable ignored){return false;}
    }
    private Object photoFragmentManager(Object fragment){
        try{
            if(!photoReady||!photoEnabled()||!photoPreset())return null;
            Object owner=((Optional<?>)fragmentModule.invoke(fragment)).orElse(null);
            if(!photoOwner(owner))return null;
            Object m=moduleZoomManager.get(owner);
            if(!isPhotoManager(m)){photoSkip("manager_unavailable");return null;}return m;
        }catch(Throwable ignored){return null;}
    }
    private boolean anyEnabled(){return enabled()||(photoReady&&photoEnabled());}
    private boolean modeEnabled(int mode){return mode==VIDEO_MODE?enabled():mode==PHOTO_MODE&&photoReady&&photoEnabled()&&photoPreset();}
    private boolean presetOwner(Object owner,int mode){return mode==VIDEO_MODE?enabled():mode==PHOTO_MODE&&photoFragmentManager(owner)!=null;}
    private boolean photoTarget(Entry e){
        try{Object m=photoFragmentManager(e.owner);Float clamped=m==null?null:safeTarget(m,e.target);
            return clamped!=null&&ManualTracking.valid(e.target)&&Math.abs(clamped-e.target)<=EPS;}
        catch(Throwable ignored){return false;}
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
        if(onMain()&&anyEnabled()){
            Object a=c.getArgs().get(0);
            if(a instanceof ValueAnimator)r=nativeRuns.get(a);
        }
        if(r==null||!r.modified||!modeEnabled(r.mode)||index!=r.source.equals("INDEX"))return c.proceed();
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
            eligible=r!=null&&r.modified&&onMain()&&modeEnabled(r.mode)&&hintHookReady
                &&(index?indexHintReady:toggleHintReady)&&index==r.source.equals("INDEX")
                &&(r.mode==VIDEO_MODE?videoManager.isInstance(manager)&&alive(manager):photoEligible(manager))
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
        if(!r.bypass||!modeEnabled(r.mode)||!directPreset()){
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
                    if(request!=null&&result!=null){observeLens(t,result,now);info("V11_RESULT id="+t.id+" elapsed="+(now-t.started)
                        +" frame="+result.getFrameNumber()+" requestRatio="+request.get(CaptureRequest.CONTROL_ZOOM_RATIO)
                        +" resultRatio="+result.get(CaptureResult.CONTROL_ZOOM_RATIO)
                        +" crop="+cropSize(result.get(CaptureResult.SCALER_CROP_REGION)));}
                }catch(Throwable ignored){}
                return c.proceed();
            });
            resultTraceReady=true;
        }catch(Throwable t){info("V11_RESULT_TRACE_UNAVAILABLE "+t.getClass().getSimpleName());}
    }
    private static int lensSlot(int mode,float from,float to){return (mode==PHOTO_MODE?2:0)+(to>from?0:1);}
    private LensObservation matchingLens(int mode,float from,float to){
        LensObservation o=observedLens.get(lensSlot(mode,from,to));
        long age=o==null?-1:SystemClock.uptimeMillis()-o.at;
        return o!=null&&age>=0&&age<300000L&&MotionSmoothing.crosses(from,to,o.before,o.after)?o:null;
    }
    private boolean lensCrosses(int mode,float from,float to){return matchingLens(mode,from,to)!=null;}
    private synchronized void observeLens(Trace t,TotalCaptureResult result,long now){
        if(!t.learning||now>t.learnUntil||trace!=t||!PresetRamp.validStart(t.from,t.target))return;
        String id=result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
        Float ratio=result.get(CaptureResult.CONTROL_ZOOM_RATIO);
        if(id==null||ratio==null||!ManualTracking.valid(ratio)||ratio<Math.min(t.from,t.target)*.98f||ratio>Math.max(t.from,t.target)*1.02f)return;
        if(t.physicalId!=null&&!id.equals(t.physicalId)&&PresetRamp.validStart(t.physicalRatio,ratio)
            &&Math.abs(ratio-t.physicalRatio)>.005f&&now-t.physicalAt<=200L
            &&Math.abs(Math.log((double)ratio/t.physicalRatio))<.35
            &&(ratio-t.physicalRatio)*(t.target-t.physicalRatio)>0){
            observedLens.set(lensSlot(t.mode,t.physicalRatio,ratio),new LensObservation(t.physicalRatio,ratio,now));
            info("V16_LENS_OBS mode="+t.mode+" from="+t.physicalRatio+" to="+ratio);
        }
        t.physicalId=id;t.physicalRatio=ratio;t.physicalAt=now;
    }
    private static String cropSize(Rect r){return r==null?"null":r.width()+"x"+r.height();}

    private Object indexEntry(XposedInterface.Chain c)throws Throwable{
        Entry entry=null;
        if(indexReady&&onMain()&&anyEnabled())try{
            Object owner=c.getThisObject(),arg=c.getArgs().get(0);
            Object tag=arg instanceof View?((View)arg).getTag():null;
            if(owner!=null&&presetOwner(owner,fragmentMode.getInt(owner))&&indexTagRatio.getDeclaringClass().isInstance(tag)){
                Object value=indexTagRatio.get(tag);
                if(value instanceof Float)entry=new Entry(owner,indexAnimator.get(owner),indexAnimator,(Float)value,4,true);
            }
        }catch(Throwable t){info("V11_INDEX_SKIP "+t.getClass().getSimpleName());}
        return enter(c,entry);
    }
    private Object toggleEntry(XposedInterface.Chain c)throws Throwable{
        Entry entry=null;
        if(toggleReady&&onMain()&&anyEnabled())try{
            Object owner=c.getThisObject();
            float target=(Float)c.getArgs().get(0);
            int action=(Integer)c.getArgs().get(1);
            if(owner!=null&&presetOwner(owner,fragmentMode.getInt(owner))&&(action==0||action==25))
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
        if(e==null||!configReady||!onMain()||!anyEnabled())return result;
        try{
            Object arg=c.getArgs().get(0);
            if(!(arg instanceof ValueAnimator)||arg==e.oldAnimator||e.field.get(e.owner)!=arg)return result;
            e.mode=fragmentMode.getInt(e.owner);
            if(!presetOwner(e.owner,e.mode))return result;
            final boolean numbered=e.mode==PHOTO_MODE?photoTarget(e):knownPreset(e.target);
            ValueAnimator a=(ValueAnimator)arg;
            if(a.isRunning()||nativeRuns.containsKey(a))return result;
            long stock=a.getDuration();
            TimeInterpolator original=a.getInterpolator();
            boolean applied=false;
            int ms=duration();
            PresetRamp.Curve ramp=PresetRamp.Curve.defaults();
            float from=Float.NaN;
            boolean adaptive=false,separate=false;
            float handoff=0;boolean lensExtended=false;
            PresetRamp.LogMapper mapper=null;
            CinematicMotion.LensGlide glide=null;boolean cinema=false;
            // V13 preferences are consulted exclusively in a verified preset
            // animator construction. Manual following has separate preferences.
            // Missing preferences or camera symbols fall back to the proven defaults.
            if(numbered){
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
                cinema=ramp.profile==PresetRamp.CINEMA_GLIDE;
                ms=cinema?CinematicMotion.timing(cinemaDuration(),adaptive,from,e.target):PresetRamp.timing(ms,adaptive,from,e.target);
                boolean lensTiming=advancedFlag(MotionSmoothing.LENS_TIMING);
                boolean lensGlide=cinema&&mapper!=null&&advancedFlag(CinematicMotion.LENS_GLIDE);
                if((lensTiming||lensGlide)&&rearFragment(e.owner)&&matchingFactory(e,a)){
                    LensObservation observed=matchingLens(e.mode,e.factoryFrom,e.factoryTo);
                    if(observed!=null){
                        if(lensTiming){
                            int before=ms;
                            ms=cinema?CinematicMotion.clampDuration(ms+Math.min(80,Math.max(20,ms/6))):MotionSmoothing.lensDuration(ms);
                            lensExtended=ms!=before;
                        }
                        if(lensGlide)glide=CinematicMotion.LensGlide.build(e.factoryFrom,e.factoryTo,observed.before,observed.after);
                    }
                }
                // Only a measured recent, same-direction handoff with matching
                // start and a verified log mapper may modify the chosen shape.
                if(advancedFlag(MotionSmoothing.HANDOFF)&&mapper!=null&&recent!=null&&recent.mode==e.mode
                    &&recent.owner.get()==e.owner&&SystemClock.uptimeMillis()-recent.time<=120L
                    &&PresetRamp.validStart(recent.actual,e.factoryFrom)
                    &&Math.abs(recent.actual-e.factoryFrom)<=Math.max(.015f,e.factoryFrom*.015f)){
                    handoff=cinema?CinematicMotion.handoffWeight(recent.velocity,e.factoryFrom,e.factoryTo,ms):MotionSmoothing.handoffWeight(recent.velocity,e.factoryFrom,e.factoryTo,ms);
                }
            }
            // Non-numbered targets keep the native curve, but still avoid
            // manual following. No change to spline values or camera requests.
            if(numbered)try{
                a.setDuration(ms);
                final PresetRamp.Curve selected=ramp;
                final PresetRamp.LogMapper mapped=mapper;final float weight=handoff;
                final boolean cinematic=cinema;final CinematicMotion.LensGlide lensMap=glide;
                a.setInterpolator(mapped==null?selected::evaluate:t->{
                    float p=selected.evaluate(t);
                    if(weight!=0)p=cinematic?CinematicMotion.blend(p,t,weight):MotionSmoothing.blend(p,t,weight);
                    if(lensMap!=null)p=lensMap.progress(p);
                    return mapped.position(p);
                });
                applied=true;
            }catch(Throwable failure){
                try{a.setDuration(stock);}catch(Throwable ignored){}
                try{a.setInterpolator(original);}catch(Throwable ignored){}
                info("V11_ANIMATOR_SKIP "+failure.getClass().getSimpleName());
            }
            stopManualRamps();
            NativeRun run=new NativeRun(++sequence,e,(int)Math.min(Integer.MAX_VALUE,Math.max(0,a.getDuration())),applied,directPreset(),applied&&(advancedFlag(MotionSmoothing.LENS_TIMING)||(cinema&&mapper!=null&&advancedFlag(CinematicMotion.LENS_GLIDE)))&&matchingFactory(e,a)&&rearFragment(e.owner));
            nativeRuns.put(a,run);
            if(applied&&cinema)info("V17_CINEMA id="+run.id+" mode="+run.mode+" duration="+run.duration+" from="+from+" target="+run.target+" mapping="+(mapper!=null?"log-native":"normalized-fallback")+" handoff="+handoff+" lensGlide="+(glide!=null)+" lensTiming="+lensExtended);
            if(applied)info("V16_PRESET mode="+run.mode+" handoff="+handoff+" lensTiming="+lensExtended+" id="+run.id+" source="+run.source+" from="+from+" target="+run.target+" rangeAdaptive="+(adaptive&&PresetRamp.validStart(from,e.target))+" curve="+ramp.key()+" mapping="+(mapper!=null?"log-native":ramp.perceptual()?"normalized-fallback":"legacy")+" duration="+run.duration);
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
        if(anyEnabled())stopManualRamps();
        try{return c.proceed();}
        finally{
            if(oldDepth==0)nativeDepth.remove();else nativeDepth.set(oldDepth);
            if(old==null)nativeRun.remove();else nativeRun.set(old);
            if(terminal!=0&&run!=null){
                nativeRuns.remove(a);
                Trace active=trace;if(terminal==2&&active!=null&&active.id==run.id)active.learning=false;
                if(terminal==2&&run.modified&&run.frames>1&&Float.isFinite(run.velocity))recent=new RecentMotion(run);
                else if(terminal==1)recent=null;
                info((terminal==1?"V11_DONE":"V11_CANCEL")+" id="+run.id+" source="+run.source+
                    " target="+run.target+" requested="+run.lastRequested+" manager="+run.lastActual+
                    " frames="+run.frames+" requestedReversals="+run.requestedReversals+
                    " managerReversals="+run.actualReversals+" rejected="+run.rejected+" hintCleared="+run.hintCleared+
                    " elapsed="+(SystemClock.uptimeMillis()-run.began));
                if(run.modified)info("V17_PACING id="+run.id+" nativeRequests="+run.frames+" maxGapMs="+run.largestGap+" gapsOver50Ms="+run.gapsOver50+" rejected="+run.rejected+" canceled="+(terminal==2));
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
            for(ManualFollow r:manualRamps.values())r.cancel("native");
            manualRamps.clear();
        }
        manualStockUntil.clear();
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
            long now=SystemClock.uptimeMillis();
            if(run.frames>0&&now>=run.lastFrameAt){long gap=now-run.lastFrameAt;run.largestGap=Math.max(run.largestGap,gap);if(gap>50)run.gapsOver50++;}
            if(run.frames>0&&Boolean.TRUE.equals(result)&&PresetRamp.validStart(run.lastActual,actual)&&now>run.lastFrameAt&&now-run.lastFrameAt<=100L){
                float measured=(float)(Math.log((double)actual/run.lastActual)/(now-run.lastFrameAt));
                run.velocity=Float.isFinite(run.velocity)?(.6f*measured+.4f*run.velocity):measured;
            }
            run.lastFrameAt=now;run.lastRequested=requested;run.lastActual=actual;run.frames++;
            if(Boolean.FALSE.equals(result))run.rejected++;
            long elapsed=SystemClock.uptimeMillis()-run.began;
            if(run.frames==1||elapsed>=run.nextSample*(long)Math.max(1,run.duration/4)){
                info("V11_STEP id="+run.id+" elapsed="+elapsed+" requested="+requested+" manager="+actual+" accepted="+result);
                run.nextSample=(int)(elapsed/Math.max(1,run.duration/4))+1;
            }
        }catch(Throwable ignored){}
        return result;
    }

    // Preserve the native preset path exactly. Only action 3 (continuous slider
    // movement observed on this camera build) uses the new follower. Numeric
    // ratios such as 1x/2x/5x are NOT used to identify gestures.
    private Object onZoom(XposedInterface.Chain c)throws Throwable{
        Object manager=c.getThisObject();
        if(manager==null||videoManager==null||!videoManager.isInstance(manager))return c.proceed();
        return onManagedZoom(c,manager,false);
    }
    private Object onPhotoZoom(XposedInterface.Chain c)throws Throwable{
        Object m=c.getThisObject();if(!photoReady||!isPhotoManager(m))return c.proceed();
        return onManagedZoom(c,m,true);
    }
    private Object onManagedZoom(XposedInterface.Chain c,Object manager,boolean photo)throws Throwable{
        if(Boolean.TRUE.equals(replay.get()))return c.proceed();
        if(!onMain()){foreignGeneration.incrementAndGet();return c.proceed();}
        if(!trackingActive(manager,photo)){
            cancelManual(manager,"disabled_or_inactive");manualStockUntil.remove(manager);
            return c.proceed();
        }
        int action=(Integer)c.getArgs().get(1);
        if(nativeDepth.get()>0||constructing.get()!=null||action==4||hasNativeRun()||(!toggleReady&&(action==0||action==25))){
            stopManualRamps();
            return nativeRequest(c,manager,nativeRun.get());
        }
        // Pinch, unknown actions, native direct selections and the stock-manual
        // option pass through, including their original return values.
        if(!(photo?photoSlider():manualSmooth())||action!=SLIDER_ACTION){
            cancelManual(manager,"stock_action");manualStockUntil.remove(manager);
            return c.proceed();
        }
        long clock=SystemClock.uptimeMillis();
        Long backoff=manualStockUntil.get(manager);
        if(backoff!=null&&clock<backoff)return c.proceed();
        manualStockUntil.remove(manager);
        cancelOtherManual(manager);
        ManualFollow old=manualRamps.get(manager),first=null;
        float value=Float.NaN,from=Float.NaN;
        try{
            Float target=safeTarget(manager,(Float)c.getArgs().get(0));
            from=readRatio(manager);
            if(target==null||!ManualTracking.valid(from)||ManualTracking.near(from,target)){
                cancelManual(manager,"at_target_or_invalid");
            }else if(old!=null&&!old.cancelled&&old.generation==foreignGeneration.get()){
                // A drag only replaces the latest target. A single frame callback
                // survives crossings, direction changes and repeated high-rate input.
                old.retarget(target,clock);
                if(old.queue())return Boolean.TRUE; // accepted for coalesced processing
                old.finish(manager,"schedule",true);
            }else{
                cancelManual(manager,"new_generation");
                int response=manualResponse();
                value=ManualTracking.next(from,target,16L,response,false);
                Float safe=safeTarget(manager,value);
                if(safe!=null&&ManualTracking.valid(safe)){
                    value=safe;
                    ManualFollow r=new ManualFollow(manager,target,response,Choreographer.getInstance(),clock,photo);
                    manualRamps.put(manager,r);
                    if(r.queue()){
                        first=r;
                        if(r.logRun)info("V16_MANUAL_START mode="+(photo?PHOTO_MODE:VIDEO_MODE)+" from="+from+" target="+target+" response="+response+" action="+action);
                    }else r.finish(manager,"schedule",true);
                }
            }
        }catch(Throwable t){
            cancelManual(manager,"setup");manualFallback(manager,"setup_"+t.getClass().getSimpleName());
        }
        // Never invoke stock twice on a throwable: the only c.proceed after
        // preparation is either the unchanged call OR the immediate first step.
        if(first==null)return c.proceed();
        Object result;
        long dispatch=SystemClock.uptimeMillis();
        try{
            replay.set(true);
            result=c.proceed(new Object[]{value,action});
        }catch(Throwable failure){
            first.finish(manager,"first_error",true);
            throw failure;
        }finally{replay.remove();}
        first.afterDispatch(manager,from,result,dispatch);
        return result;
    }
    private void cancelManual(Object manager,String reason){
        ManualFollow old=manualRamps.remove(manager);
        if(old!=null)old.cancel(reason);
    }
    private void cancelOtherManual(Object manager){
        // A newly active eligible manager supersedes any earlier one.
        Iterator<Map.Entry<Object,ManualFollow>> it=manualRamps.entrySet().iterator();
        while(it.hasNext()){
            Map.Entry<Object,ManualFollow> entry=it.next();
            if(entry.getKey()!=manager){entry.getValue().cancel("manager_changed");it.remove();}
        }
    }
    private void manualFallback(Object manager,String reason){
        long now=SystemClock.uptimeMillis();
        manualStockUntil.put(manager,now+MANUAL_BACKOFF_MS);
        if(now-lastManualFallbackLog>=500L){
            lastManualFallbackLog=now;info("V16_MANUAL_FALLBACK reason="+reason+" stockMs="+MANUAL_BACKOFF_MS);
        }
    }
    private final class ManualFollow implements Choreographer.FrameCallback{
        final WeakReference<Object> manager;
        final Choreographer scheduler;
        final int response,generation=foreignGeneration.get();
        final boolean photo;
        final long began;
        final boolean logRun=manualLogs++<50;
        float target;
        long lastInput,lastDispatch,nextAt,maxCost;
        int inputs=1,sends,stalled;
        boolean cancelled,pending;
        ManualFollow(Object m,float target,int response,Choreographer frameClock,long now,boolean photo){
            this.photo=photo;
            manager=new WeakReference<>(m);this.target=target;this.response=response;scheduler=frameClock;
            began=lastInput=lastDispatch=now;nextAt=now+ManualTracking.MIN_INTERVAL_MS;
        }
        void retarget(float latest,long now){target=latest;lastInput=now;inputs++;}
        boolean queue(){
            if(cancelled)return false;
            if(pending)return true;
            try{scheduler.postFrameCallback(this);pending=true;return true;}
            catch(Throwable ignored){return false;}
        }
        void cancel(String reason){
            if(cancelled)return;
            cancelled=true;
            if(pending){try{scheduler.removeFrameCallback(this);}catch(Throwable ignored){}pending=false;}
            if(logRun)info("V16_MANUAL_END reason="+reason+" inputs="+inputs+" sends="+sends
                +" target="+target+" maxSetterMs="+maxCost+" elapsed="+(SystemClock.uptimeMillis()-began));
        }
        void finish(Object m,String reason,boolean fallback){
            if(manualRamps.get(m)==this){manualRamps.remove(m);if(fallback)manualFallback(m,reason);}
            cancel(reason);
        }
        void afterDispatch(Object m,float before,Object result,long dispatch){
            // No work or fallback from stale sessions that were canceled by
            // synchronous camera callbacks.
            if(cancelled||manualRamps.get(m)!=this)return;
            long now=SystemClock.uptimeMillis();
            sends++;lastDispatch=dispatch;nextAt=now+ManualTracking.MIN_INTERVAL_MS;
            maxCost=Math.max(maxCost,now-dispatch);
            float actual=readRatio(m);
            if(!ManualTracking.valid(actual)){finish(m,"invalid_feedback",true);return;}
            if(ManualTracking.near(actual,target)){finish(m,"settled",false);return;}
            if(!Boolean.TRUE.equals(result)){finish(m,"rejected",true);return;}
            if(Math.abs(actual-before)<.0005f)stalled++;else stalled=0;
            if(stalled>=3){finish(m,"no_progress",true);return;}
            if(!queue())finish(m,"schedule",true);
        }
        @Override public void doFrame(long frameTimeNanos){
            pending=false;
            Object m=manager.get();
            if(cancelled||m==null||manualRamps.get(m)!=this)return;
            if(generation!=foreignGeneration.get()||!trackingActive(m,photo)||!(photo?photoSlider():manualSmooth())||hasNativeRun()){
                finish(m,"handoff",false);return;
            }
            long clock=SystemClock.uptimeMillis();
            // Pace native submissions on display frames. No accumulating
            // delayed messages, no catch-up burst, at most one next callback.
            if(clock<nextAt){if(!queue())finish(m,"schedule",true);return;}
            try{
                Float safeGoal=safeTarget(m,target);
                float actual=readRatio(m);
                if(safeGoal==null||!ManualTracking.valid(actual)){finish(m,"range_or_feedback",true);return;}
                target=safeGoal;
                if(ManualTracking.near(actual,target)){finish(m,"settled",false);return;}
                // Short, bounded tail once input stops. A blocked/rejecting
                // camera may not be retried indefinitely or forced to a target.
                long idle=clock-lastInput;
                if(idle>Math.min(1100L,Math.max(450L,response*3L))){finish(m,"idle_timeout",true);return;}
                float next=ManualTracking.next(actual,target,clock-lastDispatch,response,idle>=Math.min(950L,response*2L));
                Float safe=safeTarget(m,next);
                if(safe==null||!ManualTracking.valid(safe)){finish(m,"invalid_step",true);return;}
                Object result;
                long dispatch=SystemClock.uptimeMillis();
                try{replay.set(true);result=(photo?photoSetter:setter).invoke(m,safe,SLIDER_ACTION);}
                finally{replay.remove();}
                afterDispatch(m,actual,result,dispatch);
            }catch(Throwable t){finish(m,"frame_"+t.getClass().getSimpleName(),true);}
        }
    }

    private float readPresetStart(Entry e){
        try{
            float result=e.index?(indexStartRatio==null?Float.NaN:((Float)indexStartRatio.invoke(null,e.mode==PHOTO_MODE?PHOTO_MODE:VIDEO_MODE))):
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
    private boolean trackingActive(Object m,boolean photo){return photo?photoEligible(m):enabled()&&alive(m);}
    private boolean photoEnabled(){try{return prefs!=null&&prefs.getBoolean(MotionSmoothing.PHOTO,false);}catch(Throwable t){return false;}}
    private boolean photoPreset(){try{return prefs!=null&&prefs.getBoolean(MotionSmoothing.PHOTO_PRESET,true);}catch(Throwable t){return false;}}
    private boolean photoSlider(){try{return prefs!=null&&prefs.getBoolean(MotionSmoothing.PHOTO_SLIDER,true);}catch(Throwable t){return false;}}
    private boolean enabled(){try{return prefs!=null&&prefs.getBoolean("enabled_replay_v7",false);}catch(Throwable t){return false;}}
    private boolean manualSmooth(){try{return prefs!=null&&prefs.getBoolean(ManualTracking.ENABLED,true);}catch(Throwable t){return false;}}
    private int manualResponse(){try{return ManualTracking.response(prefs.getInt(ManualTracking.RESPONSE,ManualTracking.DEFAULT_RESPONSE));}catch(Throwable t){return ManualTracking.DEFAULT_RESPONSE;}}
    private boolean directPreset(){try{return prefs!=null&&prefs.getBoolean("direct_preset_v11",true);}catch(Throwable t){return false;}}
    private int cinemaDuration(){try{return CinematicMotion.clampDuration(prefs.getInt(CinematicMotion.DURATION,CinematicMotion.DEFAULT));}catch(Throwable t){return CinematicMotion.DEFAULT;}}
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
