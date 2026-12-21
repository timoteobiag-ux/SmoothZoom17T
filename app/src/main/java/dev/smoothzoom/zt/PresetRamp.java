package dev.smoothzoom.zt;

/** Pure normalized preset interpolation; no camera APIs or manual zoom state. */
public final class PresetRamp {
    private PresetRamp() {}
    public static final int CINEMATIC=0,NATURAL=1,SNAPPY=2,SLOW=3,CUSTOM=4,LINEAR=5;
    public static final String[] LABELS={"Cinematic","Natural","Snappy","Ease-in","Custom Bézier","Linear"};
    public static final String[] KEYS={"cinematic","natural","snappy","ease-in","custom-bezier","linear"};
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
        public float evaluate(float fraction){
            if(!Float.isFinite(fraction)||fraction<=0)return 0f;
            if(fraction>=1)return 1f;
            double t=fraction,r=1-t;
            switch(profile){
                case NATURAL:return (float)(t*t*(3-2*t));
                case SNAPPY:return (float)(1-r*r*r*r*r);
                case SLOW:return (float)(t*t);
                case LINEAR:return fraction;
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
