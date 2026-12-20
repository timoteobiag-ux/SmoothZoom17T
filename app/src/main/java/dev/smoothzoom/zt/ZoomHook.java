package dev.smoothzoom.zt;

import android.animation.Animator;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.content.SharedPreferences;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.animation.AccelerateDecelerateInterpolator;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedInterface;

/**
 * For the verified Camera 6.7.000480.0 P4.J preset-video path only.
 * Change its existing animator, never replay zoom commands or alter camera limits.
 */
public final class ZoomHook extends XposedModule {
    private static final String TAG="SmoothZoom17T";
    private static final String CAMERA="com.android.camera";
    private static final int VIDEO=162, KEYFRAMES=33, MAX_LOG=300;
    private final AtomicInteger lines=new AtomicInteger();
    private final ThreadLocal<Session> building=new ThreadLocal<>(), frame=new ThreadLocal<>();
    // All map accesses on the camera main thread. Sessions do not retain map keys.
    private final WeakHashMap<ValueAnimator,Session> sessions=new WeakHashMap<>();
    private final TimeInterpolator easing=new AccelerateDecelerateInterpolator();
    private SharedPreferences prefs;
    private String process="";
    private boolean installed;
    private Field nativeAnimator, nativeStartRatio, modeField, mapperField;
    private Method mapRatio, getZoom;
    private Class<?> videoManager;
    private int seq, skips;

    private static final class Session {
        final int id, mode, action;
        final WeakReference<Object> owner;
        final float from, to;
        final int duration;
        final boolean apply;
        long startAt=-1, lastSample=-1;
        int frames, requests, accepted;
        float first=Float.NaN,last=Float.NaN,actual=Float.NaN;
        boolean configured, ended;
        Session(Object owner,int id,int mode,int action,float from,float to,int duration,boolean apply){
            this.owner=new WeakReference<>(owner);
            this.id=id;this.mode=mode;this.action=action;this.from=from;this.to=to;
            this.duration=duration;this.apply=apply;
        }
    }

    @Override public void onModuleLoaded(ModuleLoadedParam p){
        process=p.getProcessName();
        info("V6_MODULE process="+process);
    }
    @Override public void onPackageReady(PackageReadyParam p){
        if(installed||!CAMERA.equals(p.getPackageName())||!p.isFirstPackage()
                ||!CAMERA.equals(process))return;
        installed=true;
        ClassLoader loader=p.getClassLoader();
        try{prefs=getRemotePreferences("settings");}catch(Throwable t){info("V6_SETTINGS_ERROR "+t.getClass().getSimpleName());}
        info("V6_READY enabled="+enabled()+" duration="+duration());
        try{
            Class<?> fragment=Class.forName("P4.J",false,loader);
            Class<?> base=Class.forName("com.android.camera.fragment.h",false,loader);
            Class<?> factory=Class.forName("nt.i",false,loader);
            Class<?> mapping=Class.forName("ot.T$a",false,loader);
            nativeAnimator=field(fragment,"n",ValueAnimator.class);
            nativeStartRatio=field(fragment,"l",float.class);
            modeField=field(base,"mCurrentMode",int.class);
            mapperField=field(factory,"e",mapping);
            mapRatio=method(mapping,"b",float.class,float.class);

            // Scope creation to the exact native animation method. Hook the factory return
            // before stock attaches listeners; use start as a fallback if factory was inlined.
            bind(method(fragment,"tt",void.class,float.class,int.class,boolean.class),this::preset);
            bind(method(factory,"n",ValueAnimator.class,float.class,float.class),this::factory);
            bind(method(ValueAnimator.class,"start",void.class),this::start);
            info("V6_PRESET_HOOKS_READY");
        }catch(Throwable t){info("V6_PRESET_UNAVAILABLE "+t);}
        try{
            Class<?> cb=Class.forName("P4.x",false,loader);
            bind(method(cb,"onAnimationUpdate",void.class,ValueAnimator.class),this::update);
            info("V6_FRAME_HOOK_READY");
        }catch(Throwable t){info("V6_FRAME_UNAVAILABLE "+t.getClass().getSimpleName());}
        try{
            Class<?> end=Class.forName("P4.J$e",false,loader);
            bind(method(end,"onAnimationEnd",void.class,Animator.class),c->finish(c,"END"));
            bind(method(end,"onAnimationCancel",void.class,Animator.class),c->finish(c,"CANCEL"));
            info("V6_END_HOOKS_READY");
        }catch(Throwable t){info("V6_END_UNAVAILABLE "+t.getClass().getSimpleName());}
        try{
            Class<?> manager=Class.forName("r9.e",false,loader);
            videoManager=Class.forName("s9.L",false,loader);
            if(!manager.isAssignableFrom(videoManager))throw new IllegalStateException("manager hierarchy");
            getZoom=method(manager,"k1",float.class);
            bind(method(manager,"F0",boolean.class,float.class,int.class),this::observeRequest);
            info("V6_REQUEST_HOOK_READY");
        }catch(Throwable t){info("V6_REQUEST_UNAVAILABLE "+t.getClass().getSimpleName());}
    }
    private Field field(Class<?> c,String name,Class<?> type)throws Exception{
        Field f=c.getDeclaredField(name);
        if(f.getType()!=type)throw new IllegalStateException("field signature "+name);
        f.setAccessible(true);return f;
    }
    private Method method(Class<?> c,String name,Class<?> result,Class<?>... args)throws Exception{
        Method m=c.getDeclaredMethod(name,args);
        if(m.getReturnType()!=result)throw new IllegalStateException("method signature "+name);
        m.setAccessible(true);return m;
    }
    private void bind(Method m,XposedInterface.Hooker h){
        hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(h);
    }
    private boolean main(){return Looper.myLooper()==Looper.getMainLooper();}
    private boolean enabled(){try{return prefs!=null&&prefs.getBoolean("enabled_native_v6",false);}catch(Throwable t){return false;}}
    private int duration(){try{return Math.max(120,Math.min(1200,prefs==null?1000:prefs.getInt("duration_v6",1000)));}catch(Throwable t){return 1000;}}
    private static boolean presetRatio(float f){
        if(!Float.isFinite(f))return false;
        for(float p:new float[]{0.6f,1f,2f,5f,10f})if(Math.abs(f-p)<=Math.max(.035f,p*.015f))return true;
        return false;
    }
    private Object preset(XposedInterface.Chain c)throws Throwable{
        if(!main()||c.getThisObject()==null)return c.proceed();
        Object owner=c.getThisObject();
        float from,to;
        int mode,action;
        try{
            from=nativeStartRatio.getFloat(owner);to=(Float)c.getArg(0);
            mode=modeField.getInt(owner);action=(Integer)c.getArg(1);
        }catch(Throwable t){info("V6_PRESET_ERROR "+t.getClass().getSimpleName());return c.proceed();}
        if(mode!=VIDEO||!presetRatio(to)||!Float.isFinite(from)||from<=0||Math.abs(from-to)<.005f){
            if(skips++<12)info("V6_SKIP mode="+mode+" from="+from+" to="+to+" action="+action);
            return c.proceed();
        }
        Session s=new Session(owner,++seq,mode,action,from,to,duration(),enabled());
        info("V6_PRESET id="+s.id+" from="+s.from+" to="+s.to+" mode="+s.mode+" action="+s.action+" duration="+s.duration+" enabled="+s.apply);
        Session previous=building.get();building.set(s);
        try{
            return c.proceed();
        }finally{
            if(previous==null)building.remove();else building.set(previous);
        }
    }
    private Object factory(XposedInterface.Chain c)throws Throwable{
        Object result=c.proceed();
        Session s=building.get();
        if(!main()||s==null||!(result instanceof ValueAnimator))return result;
        try{
            if(Math.abs((Float)c.getArg(0)-s.from)>.005f||Math.abs((Float)c.getArg(1)-s.to)>.005f)return result;
            ValueAnimator a=(ValueAnimator)result;
            sessions.put(a,s);
            configure(a,s,"FACTORY");
        }catch(Throwable t){info("V6_FACTORY_ERROR id="+s.id+" "+t.getClass().getSimpleName());}
        return result;
    }
    private Object start(XposedInterface.Chain c)throws Throwable{
        if(!main()||!(c.getThisObject() instanceof ValueAnimator))return c.proceed();
        ValueAnimator a=(ValueAnimator)c.getThisObject();
        Session s=sessions.get(a);
        if(s==null){
            // Factory may be inlined by ART. Only the exact field assigned by tt
            // can use the start fallback; nested/unrelated animation starts pass through.
            Session candidate=building.get();
            if(candidate==null)return c.proceed();
            boolean matches;
            try{
                Object owner=candidate.owner.get();
                matches=owner!=null&&nativeAnimator.get(owner)==a;
            }catch(IllegalAccessException e){matches=false;}
            if(!matches)return c.proceed();
            sessions.put(a,candidate);
            s=candidate;
            configure(a,s,"START");

        }
        if(s.startAt<0){
            s.startAt=SystemClock.uptimeMillis();
            info("V6_START id="+s.id+" actualDuration="+a.getDuration());
        }
        return c.proceed();
    }
    private void configure(ValueAnimator a,Session s,String origin){
        if(s.configured||!s.apply)return;
        long stock=a.getDuration();
        if(stock<=0||stock>2000||a.isRunning())return;
        // Preserve Xiaomi's ratio -> slider coordinate transform, but feed geometrically
        // spaced ratio keyframes into its own animator. Its own listener still performs
        // the inverse mapping, direction/range checks and actual zoom submission.
        float[] points=null;
        try{
            Object mapper=mapperField.get(null);
            if(mapper==null)throw new IllegalStateException("mapping unavailable");
            points=new float[KEYFRAMES];
            double logDelta=Math.log(s.to/(double)s.from);
            float first=(Float)mapRatio.invoke(mapper,s.from),last=(Float)mapRatio.invoke(mapper,s.to);
            if(!Float.isFinite(first)||!Float.isFinite(last)||first==last)throw new IllegalStateException("degenerate mapping");
            for(int i=0;i<points.length;i++){
                float ratio=i==0?s.from:i==points.length-1?s.to:(float)(s.from*Math.exp(logDelta*i/(points.length-1)));
                float p=(Float)mapRatio.invoke(mapper,ratio);
                if(!Float.isFinite(p)||p<Math.min(first,last)||p>Math.max(first,last)||
                    (i>0&&(last>first?p<points[i-1]:p>points[i-1])))throw new IllegalStateException("nonmonotonic mapping");
                points[i]=p;
            }
        }catch(Throwable t){points=null;info("V6_CURVE_FALLBACK id="+s.id+" "+t.getClass().getSimpleName());}
        TimeInterpolator previous=a.getInterpolator();
        try{
            a.setDuration(s.duration);
            a.setInterpolator(easing);
            // Last operation; stock listeners remain untouched and use exactly this animator.
            if(points!=null)a.setFloatValues(points);
            s.configured=true;
            info("V6_CONFIG id="+s.id+" source="+origin+" stock="+stock+" duration="+a.getDuration()+" curve="+(points==null?"native":"geometric"));
        }catch(Throwable t){
            try{a.setDuration(stock);a.setInterpolator(previous);}catch(Throwable ignored){}
            info("V6_CONFIG_ERROR id="+s.id+" "+t.getClass().getSimpleName());
        }
    }
    private Object update(XposedInterface.Chain c)throws Throwable{
        if(!main()||!(c.getArg(0) instanceof ValueAnimator))return c.proceed();
        ValueAnimator a=(ValueAnimator)c.getArg(0);
        Session s=sessions.get(a);
        if(s==null||s.ended)return c.proceed();
        long now=SystemClock.uptimeMillis();
        if(s.startAt<0)s.startAt=now;
        s.frames++;
        Session previous=frame.get();frame.set(s);
        try{return c.proceed();}
        finally{
            if(previous==null)frame.remove();else frame.set(previous);
            if(s.lastSample<0||now-s.lastSample>=200){
                s.lastSample=now;
                try{info("V6_FRAME id="+s.id+" elapsed="+(now-s.startAt)+" play="+a.getCurrentPlayTime()+" frames="+s.frames+" requests="+s.requests+" value="+s.last+" actual="+s.actual);}
                catch(Throwable ignored){}
            }
        }
    }
    private Object observeRequest(XposedInterface.Chain c)throws Throwable{
        Session s=frame.get();
        if(s==null||!main()||videoManager==null||!videoManager.isInstance(c.getThisObject()))return c.proceed();
        float requested=(Float)c.getArg(0);
        Object result=c.proceed();
        try{
            if(s.requests==0)s.first=requested;
            s.last=requested;s.requests++;
            if(Boolean.TRUE.equals(result))s.accepted++;
            s.actual=(Float)getZoom.invoke(c.getThisObject());
        }catch(Throwable ignored){}
        return result;
    }
    private Object finish(XposedInterface.Chain c,String why)throws Throwable{
        if(!main()||!(c.getArg(0) instanceof ValueAnimator))return c.proceed();
        ValueAnimator a=(ValueAnimator)c.getArg(0);
        Session s=sessions.get(a);
        try{return c.proceed();}
        finally{
            if(s!=null&&!s.ended){
                s.ended=true;sessions.remove(a);
                long elapsed=s.startAt<0?-1:SystemClock.uptimeMillis()-s.startAt;
                info("V6_"+why+" id="+s.id+" elapsed="+elapsed+" frames="+s.frames+" requests="+s.requests+" accepted="+s.accepted+" first="+s.first+" last="+s.last+" actual="+s.actual);
            }
        }
    }
    private void info(String message){
        if(lines.incrementAndGet()>MAX_LOG)return;
        try{Log.w(TAG,message);}catch(Throwable ignored){}
        try{log(Log.WARN,TAG,message);}catch(Throwable ignored){}
    }
}
