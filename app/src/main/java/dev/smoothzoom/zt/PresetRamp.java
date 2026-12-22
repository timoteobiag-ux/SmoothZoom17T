package dev.smoothzoom.zt;

/** Pure normalized preset interpolation; no camera APIs or manual zoom state. */
public final class PresetRamp {
    private PresetRamp() {}
    public static final int CINEMATIC=0,NATURAL=1,SNAPPY=2,SLOW=3,CUSTOM=4,LINEAR=5,PERCEPTUAL=6,SILKY=7,FLUID=8,PRECISION=9,CINEMA_GLIDE=10;
    public static final String[] LABELS={"Cinematic","Natural","Snappy","Ease-in","Custom Bézier","Linear","Perceptual","Silky","Fluid (Vivo-inspired)","Precision (Huawei-inspired)","Cinema Glide"};
    public static final String[] KEYS={"cinematic","natural","snappy","ease-in","custom-bezier","linear","perceptual","silky","fluid","precision","cinema-glide"};
    public static final String IN="ramp_v13_in_", OUT="ramp_v13_out_", SEPARATE="ramp_v13_separate", ADAPTIVE="ramp_v13_adaptive";
    public static final int[] DEFAULT_POINTS={333,1000,667,1000};
    private static int bound(int n){return Math.max(0,Math.min(1000,n));}
    public static final class Curve {
        public final int profile,x1,y1,x2,y2;
        public Curve(int profile,int x1,int y1,int x2,int y2){
            this.profile=profile>=0&&profile<LABELS.length?profile:CINEMATIC;
            // Ordered control points guarantee continuous, non-reversing output.
            this.x1=Math.min(bound(x1),bound(x2));this.x2=Math.max(bound(x1),bound(x2));
            this.y1=Math.min(bound(y1),bound(y2));this.y2=Math.max(bound(y1),bound(y2));
        }
        public static Curve defaults(){return new Curve(CINEMATIC,333,1000,667,1000);}
        public Curve withProfile(int p){return new Curve(p,x1,y1,x2,y2);}
        public Curve withPoint(int point,int x,int y){
            return point==1?new Curve(profile,Math.min(bound(x),x2),Math.min(bound(y),y2),x2,y2):
                new Curve(profile,x1,y1,Math.max(bound(x),x1),Math.max(bound(y),y1));
        }
        public String label(){return LABELS[profile];}
        public String key(){return KEYS[profile];}
        public boolean perceptual(){return profile==PERCEPTUAL||profile==SILKY||profile==FLUID||profile==PRECISION||profile==CINEMA_GLIDE;}
        /** Preview of the intended magnification, not a measured camera image. */
        public float previewRatio(float from,float to,float fraction){
            float progress=evaluate(fraction);
            if(!perceptual()||!validStart(from,to))return from+(to-from)*progress;
            if(progress<=0)return from;
            if(progress>=1)return to;
            return (float)(from*Math.exp(Math.log((double)to/from)*progress));
        }
        public float evaluate(float fraction){
            if(!Float.isFinite(fraction)||fraction<=0)return 0f;
            if(fraction>=1)return 1f;
            double t=fraction,r=1-t;
            switch(profile){
                case CINEMA_GLIDE:return CinematicMotion.ease(fraction);
                case NATURAL:return (float)(t*t*(3-2*t));
                case SNAPPY:return (float)(1-r*r*r*r*r);
                case SLOW:return (float)(t*t);
                case LINEAR:return fraction;
                // Asymmetric beta(3,5) CDF: soft launch, long deceleration.
                case PERCEPTUAL:return (float)(t*t*t*(35+t*(-105+t*(126+t*(-70+15*t)))));
                // Quintic smootherstep: zero velocity and acceleration at both ends.
                case SILKY:return (float)(t*t*t*(10+t*(-15+6*t)));
                // Original normalized shapes, not OEM algorithms. Beta(3,4) and
                // beta(2,4): soft start, earlier peak and a controlled tail.
                case FLUID:return (float)(t*t*t*(20+t*(-45+t*(36-10*t))));
                case PRECISION:return (float)(t*t*(10+t*(-20+t*(15-4*t))));
                case CUSTOM:
                    // Time is the X coordinate of a cubic Bézier, not its parameter.
                    // Binary inversion is stable even with zero endpoint derivatives.
                    double lo=0,hi=1;
                    for(int i=0;i<22;i++){double u=(lo+hi)*.5;if(bezier(u,x1*.001,x2*.001)<t)lo=u;else hi=u;}
                    return (float)Math.max(0,Math.min(1,bezier((lo+hi)*.5,y1*.001,y2*.001)));
                default:return ZoomMath.presetEaseOut(fraction); // exact v0.11 behavior
            }
        }
    }
    /**
     * Invert the camera's own sampled position-to-magnification mapping once.
     * Animation frames then use a bounded lookup, with no reflection or camera writes.
     */
    public static final class LogMapper {
        private final double[] progress;
        private LogMapper(double[] progress){this.progress=progress;}
        public static LogMapper build(float from,float to,float[] samples){
            if(!validStart(from,to)||samples==null||samples.length<3||Math.abs(Math.log((double)to/from))<1e-4)return null;
            int n=samples.length;
            if(!validStart(samples[0],samples[n-1])||
                Math.abs(samples[0]-from)>Math.max(.015,from*.025)||
                Math.abs(samples[n-1]-to)>Math.max(.015,to*.025))return null;
            double start=samples[0],span=Math.log(samples[n-1]/start);
            if(!Double.isFinite(span)||Math.abs(span)<1e-4||Math.signum(span)!=Math.signum((double)to-from))return null;
            double[] progress=new double[n];
            for(int i=0;i<n;i++){
                if(!Float.isFinite(samples[i])||samples[i]<=0)return null;
                double v=Math.log(samples[i]/start)/span;
                if(!Double.isFinite(v)||v< -1e-7||v>1+1e-7||(i>0&&v+1e-7<progress[i-1]))return null;
                progress[i]=Math.max(i==0?0:progress[i-1],Math.min(1,v));
            }
            progress[0]=0;progress[n-1]=1;
            return new LogMapper(progress);
        }
        public float position(float fraction){
            if(!Float.isFinite(fraction)||fraction<=0)return 0;
            if(fraction>=1)return 1;
            int lo=0,hi=progress.length-1;
            while(hi-lo>1){int m=(lo+hi)>>>1;if(progress[m]<fraction)lo=m;else hi=m;}
            double span=progress[hi]-progress[lo];
            double within=span>0?(fraction-progress[lo])/span:0;
            return (float)Math.max(0,Math.min(1,(lo+Math.max(0,Math.min(1,within)))/(progress.length-1)));
        }
    }
    private static double bezier(double t,double a,double b){double s=1-t;return 3*s*s*t*a+3*s*t*t*b+t*t*t;}
    public static boolean validStart(float from,float to){return Float.isFinite(from)&&Float.isFinite(to)&&from>0&&to>0;}
    public static Curve choose(Curve in,Curve out,boolean separate,float from,float to){
        return separate&&validStart(from,to)&&to<from?out:in;
    }
    /** Fixed mode retains the old 120–500 ms; adaptive uses log magnification distance.
     *  If the camera's real starting ratio is unavailable, never guess; use fixed timing. */
    public static int timing(int base,boolean adaptive,float from,float to){
        int fixed=ZoomMath.duration(base);
        if(!adaptive||!validStart(from,to))return fixed;
        double span=Math.min(1,Math.abs(Math.log((double)to/from))/Math.log(10.0/.6));
        return Math.max(120,Math.min(650,(int)Math.round(fixed*(.65+.85*span))));
    }
}
