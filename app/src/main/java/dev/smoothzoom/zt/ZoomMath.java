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
    public static int duration(int value) { return Math.max(120, Math.min(500,value)); }
}
