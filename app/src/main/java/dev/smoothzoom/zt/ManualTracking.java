package dev.smoothzoom.zt;

/** Stateless, time-based following for a live slider. Never restarts an easing
 * animation, never uses preset numerals, and does not depend on any camera API. */
public final class ManualTracking {
    private ManualTracking() {}
    public static final String ENABLED="manual_smooth_v15", RESPONSE="manual_response_v15";
    public static final int MIN_RESPONSE=60, MAX_RESPONSE=500, DEFAULT_RESPONSE=100;
    // Request pacing (not a promise about sensor or recorded-video FPS).
    public static final long MIN_INTERVAL_MS=24L;
    public static int response(int value){return Math.max(MIN_RESPONSE,Math.min(MAX_RESPONSE,value));}
    public static boolean valid(float n){return Float.isFinite(n)&&n>0;}
    public static boolean near(float a,float b){
        return valid(a)&&valid(b)&&Math.abs(a-b)<=Math.max(.002f,Math.min(a,b)*.0005f);
    }
    /** Log-magnification follower with adaptive catch-up. Response is the
     * approximate time to close 95% of a small fixed gap, not a preset duration.
     * A large gap shortens the response; elapsed time is capped after a stall. */
    public static float next(float current,float target,long elapsedMs,int response,boolean settle){
        if(!valid(current)||!valid(target))return Float.NaN;
        if(near(current,target)||settle)return target;
        double delta=Math.log((double)target/current);
        double dt=Math.max(1,Math.min(48,elapsedMs));
        double gap=Math.min(1,Math.abs(delta)/Math.log(2.0));
        // Preserve the proven v15 response at <=180 ms. Long settings gain
        // extra catch-up only for large gaps, so fast drags do not fall far behind.
        double extra=Math.max(0,response(response)-180)/320.0;
        double gain=1+(.65+1.15*extra)*gap;
        double alpha=-Math.expm1(-3.0*dt*gain/response(response));
        float value=(float)(current*Math.exp(delta*alpha));
        value=Math.max(Math.min(current,target),Math.min(Math.max(current,target),value));
        return near(value,target)?target:value;
    }
}
