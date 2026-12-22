package dev.smoothzoom.zt;

/** Original gentle-start, long-braking preset motion. No camera API writes. */
public final class CinematicMotion {
    private CinematicMotion() {}
    public static final String DURATION="cinema_duration_v17";
    public static final String LENS_GLIDE="lens_glide_v17";
    public static final int MIN=400,MAX=1200,DEFAULT=900;

    public static int clampDuration(int ms){return Math.max(MIN,Math.min(MAX,ms));}
    public static int timing(int ms,boolean adaptive,float from,float to){
        int fixed=clampDuration(ms);
        if(!adaptive||!PresetRamp.validStart(from,to))return fixed;
        double span=Math.min(1,Math.abs(Math.log((double)to/from))/Math.log(10.0/.6));
        return clampDuration((int)Math.round(fixed*(.55+.45*span)));
    }
    /** Blend two monotone curves. Starts from rest with zero initial weight. */
    public static float ease(float fraction){
        if(!Float.isFinite(fraction)||fraction<=0)return 0;
        if(fraction>=1)return 1;
        double t=fraction;
        // 70% quintic smootherstep + 30% asymmetric beta(3,5).
        // Both have zero velocity/acceleration at the endpoints.
        double s=t*t*t*(10+t*(-15+6*t));
        double b=t*t*t*(35+t*(-105+t*(126+t*(-70+15*t))));
        return (float)Math.max(0,Math.min(1,.7*s+.3*b));
    }
    public static float handoffWeight(float velocity,float from,float to,int duration){
        if(!PresetRamp.validStart(from,to)||from==to||!Float.isFinite(velocity))return 0;
        double slope=velocity*duration/Math.log((double)to/from);
        return Double.isFinite(slope)&&slope>0?(float)Math.min(.25,slope/4):0;
    }
    public static float blend(float p,float t,float weight){
        if(!Float.isFinite(t)||t<=0)return 0;
        if(t>=1)return 1;
        double w=Float.isFinite(weight)?Math.max(0,Math.min(.25,weight)):0,r=1.0-t;
        return (float)Math.max(0,Math.min(1,p*(1-w)+(1-r*r*r*r)*w));
    }
    /** Optional mild acceleration through a learned interval; no forced switch.
     * Generate a monotone cumulative travel-time map at construction, then use
     * its inverse on each native frame. No extra frame callback or request. */
    public static final class LensGlide {
        private final double[] time;
        private LensGlide(double[] time){this.time=time;}
        public static LensGlide build(float from,float to,float before,float after){
            if(!MotionSmoothing.crosses(from,to,before,after))return null;
            double span=Math.log((double)to/from);
            if(Math.abs(span)<.15)return null;
            double lo=Math.log((double)before/from)/span,hi=Math.log((double)after/from)/span;
            double center=(lo+hi)*.5,width=Math.max(.10,(hi-lo)*.7);
            if(!Double.isFinite(center)||!Double.isFinite(width)||lo<.08||hi>.92||hi-lo>.45)return null;
            // Keep the effect moderate; do not abruptly accelerate at boundaries.
            width=Math.min(.24,width);
            double[] table=new double[129];
            for(int i=1;i<table.length;i++){
                double p=(i-.5)/(table.length-1),d=(p-center)/width;
                table[i]=table[i-1]+1-.18*Math.exp(-.5*d*d);
            }
            double total=table[table.length-1];
            for(int i=1;i<table.length;i++)table[i]/=total;
            table[table.length-1]=1;
            return new LensGlide(table);
        }
        public float progress(float p){
            if(!Float.isFinite(p)||p<=0)return 0;
            if(p>=1)return 1;
            int lo=0,hi=time.length-1;
            while(hi-lo>1){int m=(lo+hi)>>>1;if(time[m]<p)lo=m;else hi=m;}
            return (float)((lo+(p-time[lo])/(time[hi]-time[lo]))/(time.length-1));
        }
    }
}
