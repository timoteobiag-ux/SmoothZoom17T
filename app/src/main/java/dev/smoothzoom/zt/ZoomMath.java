package dev.smoothzoom.zt;

public final class ZoomMath {
    private ZoomMath() {}
    public static float clamp(float x, float lo, float hi) {
        return Math.max(lo, Math.min(hi, x));
    }
    public static float ease(float t) {
        float clamped=clamp(t,0,1);
        float remaining=1-clamped;
        return 1-remaining*remaining;
    }
    public static float interpolate(float from, float to, float elapsedFraction) {
        return from+(to-from)*ease(elapsedFraction);
    }
    public static boolean isPreset(float x) {
        return Math.abs(x-0.6f)<0.0005f || Math.abs(x-1f)<0.0005f ||
            Math.abs(x-2f)<0.0005f || Math.abs(x-5f)<0.0005f || Math.abs(x-10f)<0.0005f;
    }
    // Smoothstep in log magnification: proportional visual movement, no overshoot.
    public static float interpolatePreset(float from, float to, float elapsedFraction) {
        float t=clamp(elapsedFraction,0,1);
        if (t<=0) return from;
        if (t>=1) return to;
        if (!(from>0) || !(to>0)) return interpolate(from,to,t);
        double smooth=t*t*(3.0-2.0*t);
        return clamp((float)Math.exp(Math.log(from)+(Math.log(to)-Math.log(from))*smooth),
                     Math.min(from,to),Math.max(from,to));
    }
    // Requested fast-to-slow curve for the native mapped zoom position.
    // No overshoot: f(0)=0, f(1)=1 and the derivative is nonnegative.
    public static float presetEaseOut(float fraction) {
        if (!Float.isFinite(fraction)) return 0f;
        float t=clamp(fraction,0f,1f);
        if(t<=0f)return 0f;
        if(t>=1f)return 1f;
        double remaining=1.0-t;
        return (float)(1.0-remaining*remaining*remaining);
    }
    public static int duration(int value) { return Math.max(120, Math.min(500,value)); }
}
