package dev.smoothzoom.zt;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.animation.LinearInterpolator;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import java.util.Locale;
import io.github.libxposed.service.XposedService;

/** UI-only refresh. Camera hooks and all remote preference keys remain unchanged. */
public final class SettingsActivity extends Activity {
    private static final int BG=0xff101722, CARD=0xff1a2433, LINE=0xff303e51,
            TEXT=0xfff2f6fc, MUTED=0xffb0bfd2, ACCENT=0xff6ee7f0,
            ON=0xff71efbc, OFF=0xffffd08b, DARK=0xff10202a;
    private static final int MATCH=-1, WRAP=-2;
    private static final float[] PRESETS={0.6f,1f,2f,5f,10f};
    private static final String[] LABELS={"0.6×","1×","2×","5×","10×"};
    private final Handler handler=new Handler(Looper.getMainLooper());
    private XposedService current;
    private SharedPreferences settings;
    private TextView status,durationText,previewValue,previewTarget;
    private Switch enable,directPreset;
    private SeekBar duration;
    private Button reset,replay;
    private final Button[] choices=new Button[PRESETS.length];
    private CurveView curve;
    private ValueAnimator previewAnimator;
    private float simulatedZoom=1f, previewFrom=1f, previewTo=5f;
    private int previewGeneration;
    private boolean loading, draggingDuration;
    private final Runnable refresh=new Runnable(){
        @Override public void run(){connect();handler.postDelayed(this,1000);}
    };

    private int dp(float n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private TextView text(String value,int size,int color){
        TextView v=new TextView(this);v.setText(value);v.setTextSize(size);v.setTextColor(color);return v;
    }
    private TextView heading(String value,int size){TextView t=text(value,size,TEXT);t.setTypeface(Typeface.DEFAULT,Typeface.BOLD);return t;}
    private LinearLayout vertical(){LinearLayout v=new LinearLayout(this);v.setOrientation(LinearLayout.VERTICAL);return v;}
    private LinearLayout horizontal(){LinearLayout v=new LinearLayout(this);v.setOrientation(LinearLayout.HORIZONTAL);v.setGravity(Gravity.CENTER_VERTICAL);return v;}
    private void add(LinearLayout parent,View child,int top){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(MATCH,WRAP);p.topMargin=dp(top);parent.addView(child,p);}
    private void weighted(LinearLayout parent,View child){parent.addView(child,new LinearLayout.LayoutParams(0,WRAP,1));}
    private GradientDrawable shape(int fill,int corner,int stroke){
        GradientDrawable b=new GradientDrawable();b.setColor(fill);b.setCornerRadius(dp(corner));if(stroke!=0)b.setStroke(dp(1),stroke);return b;
    }
    private RippleDrawable touchShape(int fill,int corner,int stroke){return new RippleDrawable(ColorStateList.valueOf(0x337be3f0),shape(fill,corner,stroke),shape(Color.WHITE,corner,0));}
    private LinearLayout card(){LinearLayout v=vertical();v.setPadding(dp(16),dp(15),dp(16),dp(15));v.setBackground(shape(CARD,22,LINE));return v;}
    private void divider(LinearLayout parent){View line=new View(this);line.setBackgroundColor(LINE);LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(MATCH,dp(1));p.topMargin=dp(15);p.bottomMargin=dp(15);parent.addView(line,p);}
    private Button button(String title){
        Button b=new Button(this);b.setText(title);b.setAllCaps(false);b.setTextSize(14);b.setTextColor(ACCENT);b.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        b.setMinWidth(0);b.setMinimumWidth(0);b.setMinHeight(dp(48));b.setMinimumHeight(dp(48));b.setPadding(dp(9),0,dp(9),0);
        b.setBackground(touchShape(0xff24364a,14,0));b.setStateListAnimator(null);return b;
    }
    private void section(LinearLayout column,String title){TextView label=heading(title,16);add(column,label,24);}
    private Switch toggle(LinearLayout card,String label,String detail){
        LinearLayout row=horizontal();LinearLayout labels=vertical();add(labels,heading(label,16),0);add(labels,text(detail,13,MUTED),5);weighted(row,labels);
        Switch s=new Switch(this);s.setContentDescription(label);s.setMinHeight(dp(48));s.setShowText(false);
        int[][] states={{-android.R.attr.state_enabled},{android.R.attr.state_checked},{}};
        s.setThumbTintList(new ColorStateList(states,new int[]{0xff778697,0xffeaffff,0xffaab8c8}));
        s.setTrackTintList(new ColorStateList(states,new int[]{0xff394657,0xff259daa,0xff4b586a}));
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(WRAP,WRAP);p.leftMargin=dp(12);row.addView(s,p);add(card,row,0);
        s.setEnabled(false);return s;
    }

    @Override public void onCreate(Bundle b){
        setTheme(android.R.style.Theme_Material_NoActionBar);
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(0);
        getWindow().setNavigationBarContrastEnforced(false);
        FrameLayout root=new FrameLayout(this);root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((v,insets)->{
            if(Build.VERSION.SDK_INT>=30){
                android.graphics.Insets safe=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
                v.setPadding(safe.left,safe.top,safe.right,safe.bottom);
            }else v.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets;
        });
        ScrollView scroll=new ScrollView(this);scroll.setFillViewport(true);scroll.setClipToPadding(false);scroll.setVerticalScrollBarEnabled(false);
        LinearLayout column=vertical();column.setPadding(dp(20),dp(20),dp(20),dp(28));
        scroll.addView(column,new FrameLayout.LayoutParams(MATCH,WRAP));root.addView(scroll,new FrameLayout.LayoutParams(MATCH,MATCH));setContentView(root);root.requestApplyInsets();

        add(column,heading("Xiaomi Smooth Zoom",28),0);
        TextView author=text("by_Timo",19,ACCENT);author.setTypeface(Typeface.DEFAULT,Typeface.BOLD);add(column,author,2);
        add(column,text("v0.12  •  Camera 6.7.000480.0",12,MUTED),7);
        status=text("Connecting to Vector…",13,OFF);status.setPadding(dp(12),dp(10),dp(12),dp(10));status.setBackground(shape(CARD,12,LINE));add(column,status,18);

        section(column,"Zoom controls");
        LinearLayout controls=card();enable=toggle(controls,"Smooth video zoom","Enable eased zoom in Video mode.");
        divider(controls);directPreset=toggle(controls,"Direct preset easing","Keep actual camera zoom tracking the eased presets.");
        add(column,controls,10);

        section(column,"Transition timing");
        LinearLayout timing=card();LinearLayout timingRow=horizontal();durationText=heading("300 ms",23);weighted(timingRow,durationText);
        reset=button("Reset");reset.setContentDescription("Reset duration to 300 milliseconds");timingRow.addView(reset,new LinearLayout.LayoutParams(WRAP,WRAP));add(timing,timingRow,0);
        add(timing,text("Shorter is faster; longer is more gradual.",13,MUTED),3);
        duration=new SeekBar(this);duration.setMax(380);duration.setProgress(180);duration.setMinimumHeight(dp(48));duration.setContentDescription("Easing duration in milliseconds");
        duration.setProgressTintList(ColorStateList.valueOf(ACCENT));duration.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));duration.setThumbTintList(ColorStateList.valueOf(ACCENT));
        add(timing,duration,10);LinearLayout limits=horizontal();weighted(limits,text("120 ms",12,MUTED));TextView max=text("500 ms",12,MUTED);limits.addView(max);add(timing,limits,1);add(column,timing,10);

        section(column,"Try the easing");
        LinearLayout demo=card();LinearLayout demoHeader=horizontal();previewValue=heading("1.00×",28);weighted(demoHeader,previewValue);replay=button("Replay");replay.setContentDescription("Replay the simulated zoom transition");demoHeader.addView(replay);add(demo,demoHeader,0);
        previewTarget=text("1× → 5×  •  cubic ease-out",13,MUTED);add(demo,previewTarget,4);
        curve=new CurveView(this);curve.setContentDescription("Cubic ease-out curve, fast at first and gradual at the end");LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(MATCH,dp(150));cp.topMargin=dp(10);demo.addView(curve,cp);
        LinearLayout presets=horizontal();for(int i=0;i<PRESETS.length;i++){
            final int index=i;Button chip=button(LABELS[i]);chip.setTextSize(13);chip.setPadding(dp(2),0,dp(2),0);chip.setContentDescription("Preview "+LABELS[i]+" zoom");
            LinearLayout.LayoutParams pp=new LinearLayout.LayoutParams(0,dp(48),1f);if(i>0)pp.leftMargin=dp(6);presets.addView(chip,pp);choices[i]=chip;chip.setOnClickListener(v->startPreview(simulatedZoom,PRESETS[index]));
        }
        add(demo,presets,12);add(demo,text("Simulation only. Tap a preset or Replay to see the timing.",12,MUTED),12);add(column,demo,10);selectPreviewTarget(5f);
        add(column,text("Force-stop and reopen Camera after saving settings. Stock lens selection, zoom limits and OIS are unchanged.",13,MUTED),22);
        duration.setEnabled(false);reset.setEnabled(false);
        enable.setOnCheckedChangeListener((button,value)->{if(!loading&&settings!=null)saveBoolean("enabled_replay_v7",value);});
        directPreset.setOnCheckedChangeListener((button,value)->{if(!loading&&settings!=null)saveBoolean("direct_preset_v11",value);});
        duration.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            @Override public void onProgressChanged(SeekBar bar,int value,boolean user){durationText.setText((value+120)+" ms");if(user&&!draggingDuration&&!loading&&settings!=null)saveDuration(value+120); }
            @Override public void onStartTrackingTouch(SeekBar bar){draggingDuration=true;}
            @Override public void onStopTrackingTouch(SeekBar bar){draggingDuration=false;if(!loading&&settings!=null)saveDuration(bar.getProgress()+120);}
        });
        reset.setOnClickListener(v->{if(settings!=null){duration.setProgress(180);saveDuration(300);}});
        replay.setOnClickListener(v->startPreview(previewFrom,previewTo));
    }

    private void setConnected(boolean ready){
        enable.setEnabled(ready);directPreset.setEnabled(ready);duration.setEnabled(ready);reset.setEnabled(ready);reset.setAlpha(ready?1f:.5f);
    }
    private void status(String value,int color){status.setText(value);status.setTextColor(color);}
    private void saveBoolean(String key,boolean value){
        try{settings.edit().putBoolean(key,value).apply();status("●  Vector connected · settings saved",ON);}
        catch(Throwable t){saveFailed();}
    }
    private void saveDuration(int value){
        try{settings.edit().putInt("duration_replay_v7",ZoomMath.duration(value)).apply();status("●  Vector connected · settings saved",ON);}
        catch(Throwable t){saveFailed();}
    }
    private void saveFailed(){settings=null;current=null;setConnected(false);status("Could not save. Reconnecting to Vector…",OFF);}
    private void connect(){
        XposedService s=((ZoomApplication)getApplication()).service;
        if(s==current&&settings!=null)return;
        if(s==null){current=null;settings=null;setConnected(false);status("●  Vector not connected · enable this module first",OFF);return;}
        try{
            settings=s.getRemotePreferences("settings");current=s;loading=true;
            enable.setChecked(settings.getBoolean("enabled_replay_v7",false));
            directPreset.setChecked(settings.getBoolean("direct_preset_v11",true));
            duration.setProgress(ZoomMath.duration(settings.getInt("duration_replay_v7",300))-120);
            setConnected(true);status("●  Vector settings connected",ON);
        }catch(Throwable t){current=null;settings=null;setConnected(false);status("Framework unavailable · retrying…",OFF);}
        finally{loading=false;}
    }

    private static String ratio(float x){return String.format(Locale.US,"%.2f×",x);}
    private void selectPreviewTarget(float target){
        for(int i=0;i<PRESETS.length;i++){boolean selected=Math.abs(PRESETS[i]-target)<.001f;Button chip=choices[i];chip.setSelected(selected);chip.setTextColor(selected?DARK:ACCENT);chip.setBackground(touchShape(selected?ACCENT:0xff24364a,14,0));}
    }
    private void startPreview(float from,float to){
        cancelPreview();previewFrom=from;previewTo=to;selectPreviewTarget(to);
        previewTarget.setText(ratio(from)+" → "+ratio(to)+"  •  cubic ease-out");
        simulatedZoom=from;previewValue.setText(ratio(from));curve.setProgress(0f);
        if(Math.abs(from-to)<.0001f){curve.setProgress(1f);return;}
        final int generation=previewGeneration;
        ValueAnimator a=ValueAnimator.ofFloat(0f,1f);previewAnimator=a;
        a.setDuration(ZoomMath.duration(duration.getProgress()+120));a.setInterpolator(new LinearInterpolator());
        a.addUpdateListener(frame->{if(generation!=previewGeneration)return;float t=(Float)frame.getAnimatedValue();float eased=ZoomMath.presetEaseOut(t);
            simulatedZoom=from+(to-from)*eased;previewValue.setText(ratio(simulatedZoom));curve.setProgress(t);
        });a.start();
    }
    private void cancelPreview(){previewGeneration++;if(previewAnimator!=null){previewAnimator.cancel();previewAnimator=null;}}
    @Override protected void onResume(){super.onResume();handler.removeCallbacks(refresh);handler.post(refresh);}
    @Override protected void onPause(){handler.removeCallbacks(refresh);cancelPreview();super.onPause();}

    /** Draws the exact normalized easing curve used by the v0.11 preset animator.
     *  The displayed zoom number is an illustrative interpolation, not live camera data. */
    private final class CurveView extends View {
        private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);private final Path path=new Path();private float progress;
        CurveView(Context context){super(context);}
        void setProgress(float t){progress=ZoomMath.clamp(t,0f,1f);invalidate();}
        @Override protected void onDraw(Canvas c){
            super.onDraw(c);float left=dp(12),right=getWidth()-dp(12),top=dp(10),bottom=getHeight()-dp(25);
            if(right<=left||bottom<=top)return;float w=right-left,h=bottom-top;
            p.setStyle(Paint.Style.FILL);p.setColor(0xff121c2a);c.drawRoundRect(0,0,getWidth(),getHeight(),dp(14),dp(14),p);
            p.setStrokeWidth(dp(1));p.setColor(LINE);for(int i=0;i<=4;i++){float f=i/4f;c.drawLine(left,top+h*f,right,top+h*f,p);c.drawLine(left+w*f,top,left+w*f,bottom,p);}
            path.reset();path.moveTo(left,bottom);for(int i=1;i<=96;i++){float t=i/96f;path.lineTo(left+w*t,bottom-h*ZoomMath.presetEaseOut(t));}
            path.lineTo(right,bottom);path.close();p.setColor(0x226ee7f0);c.drawPath(path,p);
            path.reset();path.moveTo(left,bottom);for(int i=1;i<=96;i++){float t=i/96f;path.lineTo(left+w*t,bottom-h*ZoomMath.presetEaseOut(t));}
            p.setColor(ACCENT);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(dp(2.5f));p.setStrokeCap(Paint.Cap.ROUND);c.drawPath(path,p);
            float x=left+w*progress,y=bottom-h*ZoomMath.presetEaseOut(progress);p.setStrokeWidth(dp(1));p.setColor(0x776ee7f0);c.drawLine(x,top,x,bottom,p);p.setStyle(Paint.Style.FILL);p.setColor(ACCENT);c.drawCircle(x,y,dp(4.5f),p);p.setColor(TEXT);c.drawCircle(x,y,dp(2),p);
            p.setTextSize(dp(10));p.setColor(MUTED);p.setTextAlign(Paint.Align.LEFT);c.drawText("Start",left,getHeight()-dp(7),p);p.setTextAlign(Paint.Align.RIGHT);c.drawText("End",right,getHeight()-dp(7),p);
        }
    }
}
