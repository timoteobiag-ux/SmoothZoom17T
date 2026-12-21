package dev.smoothzoom.zt;

/** Optional v16 tuning. Neither feature changes camera keys or selects lenses. */
public final class MotionSmoothing {
    private MotionSmoothing() {}
    public static final String PHOTO="photo_enabled_v16", PHOTO_PRESET="photo_preset_v16", PHOTO_SLIDER="photo_slider_v16";
    public static final String HANDOFF="preset_handoff_v16", LENS_TIMING="lens_timing_v16";
    /** Blend an existing curve with a bounded non-reversing release curve.
     * Only used when a recent same-direction measured manager velocity is
     * compatible with the stock factory's start and a verified log mapper. */
    public static float handoffWeight(float velocity,float from,float to,int duration){
        if(!PresetRamp.validStart(from,to)||!Float.isFinite(velocity)||from==to)return 0;
        double span=Math.log((double)to/from), slope=velocity*duration/span;
        if(!Double.isFinite(slope)||slope<=0)return 0;
        return (float)Math.min(.35,slope/3.0);
    }
    public static float blend(float p,float t,float weight){
        if(!Float.isFinite(t)||t<=0)return 0;if(t>=1)return 1;
        float w=Float.isFinite(weight)?ZoomMath.clamp(weight,0,.35f):0;
        return ZoomMath.clamp(p*(1-w)+ZoomMath.presetEaseOut(t)*w,0,1);
    }
    /** A observed physical-ID change is an interval, not an exact lens threshold.
     * Extend only a subsequent transition spanning the observed interval. */
    public static boolean crosses(float from,float to,float before,float after){
        if(!PresetRamp.validStart(from,to)||!PresetRamp.validStart(before,after)||from==to||before==after)return false;
        if(Math.signum(to-from)!=Math.signum(after-before))return false;
        return Math.min(from,to)<=Math.min(before,after)&&Math.max(from,to)>=Math.max(before,after);
    }
    public static int lensDuration(int ms){return Math.min(650,ms+Math.min(80,Math.max(20,ms/6)));}
}
