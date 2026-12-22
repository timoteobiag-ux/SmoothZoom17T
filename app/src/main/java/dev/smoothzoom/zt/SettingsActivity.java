package dev.smoothzoom.zt;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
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
import android.view.MotionEvent;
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

/** v0.17 controls. Existing preset preferences remain compatible. */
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
    private TextView status,durationText,previewValue,previewTarget,manualResponseText,cinemaDurationText;
    private Switch enable,directPreset,adaptive,separate,manualSmooth,photoEnable,photoPreset,photoSlider,handoff,lensTiming,lensGlide;
    private Button profileButton,directionButton,resetCurve;
    private CurveView editorCurve;
    private TextView editorSummary;
    private PresetRamp.Curve inCurve=PresetRamp.Curve.defaults(),outCurve=PresetRamp.Curve.defaults(),shownCurve=PresetRamp.Curve.defaults();
    private boolean editingOut;
    private SeekBar duration,manualResponse,cinemaDuration;
    private Button reset,replay,manualReset,cinemaReset;
    private final Button[] choices=new Button[PRESETS.length];
    private CurveView curve;
    private ValueAnimator previewAnimator;
    private float simulatedZoom=1f, previewFrom=1f, previewTo=5f;
    private int previewGeneration;
    private boolean loading, draggingDuration, draggingManual,draggingCinema;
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
        add(column,text("v0.17  •  Camera 6.7.000480.0",12,MUTED),7);
        status=text("Connecting to Vector…",13,OFF);status.setPadding(dp(12),dp(10),dp(12),dp(10));status.setBackground(shape(CARD,12,LINE));add(column,status,18);

        section(column,"Zoom controls");
        LinearLayout controls=card();enable=toggle(controls,"Smooth video zoom","Enable video zoom hooks, including your preset ramps.");
        divider(controls);photoEnable=toggle(controls,"Smooth photo zoom (beta)","Rear Photo mode. Enable separately after checking Video.");
        divider(controls);photoPreset=toggle(controls,"Photo preset easing","Use the selected preset curve in rear Photo mode.");
        divider(controls);directPreset=toggle(controls,"Direct preset easing","Keep actual camera zoom tracking the eased presets in enabled modes.");
        add(column,controls,10);

        section(column,"Preset transition timing");
        LinearLayout timing=card();LinearLayout timingRow=horizontal();durationText=heading("300 ms",23);weighted(timingRow,durationText);
        reset=button("Reset");reset.setContentDescription("Reset duration to 300 milliseconds");timingRow.addView(reset,new LinearLayout.LayoutParams(WRAP,WRAP));add(timing,timingRow,0);
        add(timing,text("Shorter is faster; longer is more gradual.",13,MUTED),3);
        duration=new SeekBar(this);duration.setMax(380);duration.setProgress(180);duration.setMinimumHeight(dp(48));duration.setContentDescription("Easing duration in milliseconds");
        duration.setProgressTintList(ColorStateList.valueOf(ACCENT));duration.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));duration.setThumbTintList(ColorStateList.valueOf(ACCENT));
        add(timing,duration,10);LinearLayout limits=horizontal();weighted(limits,text("120 ms",12,MUTED));TextView max=text("500 ms",12,MUTED);limits.addView(max);add(timing,limits,1);
        divider(timing);adaptive=toggle(timing,"Adaptive preset timing","Short jumps are quicker; large jumps take longer. Standard profiles: 120–650 ms.");
        divider(timing);
        LinearLayout cinemaRow=horizontal();cinemaDurationText=heading("900 ms",23);weighted(cinemaRow,cinemaDurationText);
        cinemaReset=button("Reset");cinemaReset.setContentDescription("Reset Cinema Glide duration to 900 milliseconds");cinemaRow.addView(cinemaReset);add(timing,cinemaRow,0);
        add(timing,text("Cinema Glide duration · only used by that ramp. Adaptive timing shortens smaller jumps.",13,MUTED),4);
        cinemaDuration=new SeekBar(this);cinemaDuration.setMax((CinematicMotion.MAX-CinematicMotion.MIN)/10);cinemaDuration.setProgress((CinematicMotion.DEFAULT-CinematicMotion.MIN)/10);
        cinemaDuration.setMinimumHeight(dp(48));cinemaDuration.setContentDescription("Cinema Glide preset duration");
        cinemaDuration.setProgressTintList(ColorStateList.valueOf(ACCENT));cinemaDuration.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));cinemaDuration.setThumbTintList(ColorStateList.valueOf(ACCENT));
        add(timing,cinemaDuration,10);LinearLayout cinemaLimits=horizontal();weighted(cinemaLimits,text("400 ms",12,MUTED));cinemaLimits.addView(text("1200 ms",12,MUTED));add(timing,cinemaLimits,1);
        add(column,timing,10);

        section(column,"Manual zoom");
        LinearLayout manual=card();
        manualSmooth=toggle(manual,"Video slider tracking","Follow your drag continuously. Turn off for stock manual zoom; presets stay eased.");
        divider(manual);photoSlider=toggle(manual,"Photo slider tracking","Use the responsive follower in enabled rear Photo mode.");divider(manual);
        LinearLayout responseRow=horizontal();
        manualResponseText=heading("100 ms",23);weighted(responseRow,manualResponseText);
        manualReset=button("Reset");manualReset.setContentDescription("Reset manual responsiveness to 100 milliseconds");responseRow.addView(manualReset,new LinearLayout.LayoutParams(WRAP,WRAP));add(manual,responseRow,0);
        add(manual,text("Slider response: faster on the left, gentler on the right. Separate from preset duration.",13,MUTED),4);
        manualResponse=new SeekBar(this);manualResponse.setMax((ManualTracking.MAX_RESPONSE-ManualTracking.MIN_RESPONSE)/10);
        manualResponse.setProgress((ManualTracking.DEFAULT_RESPONSE-ManualTracking.MIN_RESPONSE)/10);
        manualResponse.setMinimumHeight(dp(48));manualResponse.setContentDescription("Manual slider responsiveness in milliseconds");
        manualResponse.setProgressTintList(ColorStateList.valueOf(ACCENT));manualResponse.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));manualResponse.setThumbTintList(ColorStateList.valueOf(ACCENT));
        add(manual,manualResponse,10);LinearLayout manualLimits=horizontal();
        weighted(manualLimits,text("60 ms · fast",12,MUTED));manualLimits.addView(text("500 ms · gentle",12,MUTED));add(manual,manualLimits,1);
        add(column,manual,10);

        section(column,"Advanced motion");
        LinearLayout advanced=card();handoff=toggle(advanced,"Smooth preset handoff (beta)","Carry a little motion into a rapid tap with a matching log-mapped start. Reversals keep the selected curve.");
        divider(advanced);lensTiming=toggle(advanced,"Lens-aware timing (beta)","If the camera reports a physical lens change, allow slightly longer future transitions across that range. No forced lens switching.");
        divider(advanced);lensGlide=toggle(advanced,"Cinema lens glide (experimental)","Only Cinema Glide: slightly speed through a previously observed physical lens transition. Needs camera metadata; no lens forcing.");
        add(column,advanced,10);
        section(column,"Ramp editor");
        LinearLayout editor=card();separate=toggle(editor,"Separate zoom-in / zoom-out","Choose different curves in each direction.");
        divider(editor);LinearLayout editorRow=horizontal();profileButton=button("Cinematic ▾");weighted(editorRow,profileButton);
        directionButton=button("Both directions");LinearLayout.LayoutParams directionParams=new LinearLayout.LayoutParams(WRAP,WRAP);directionParams.leftMargin=dp(8);editorRow.addView(directionButton,directionParams);add(editor,editorRow,0);
        editorSummary=text("Cubic ease-out · fast start, gentle finish",13,MUTED);add(editor,editorSummary,10);
        editorCurve=new CurveView(this,true);editorCurve.setContentDescription("Preset easing curve editor. Choose Custom Bézier to drag the control points.");LinearLayout.LayoutParams editorGraphParams=new LinearLayout.LayoutParams(MATCH,dp(180));editorGraphParams.topMargin=dp(12);editor.addView(editorCurve,editorGraphParams);
        resetCurve=button("Reset curve");add(editor,resetCurve,10);add(column,editor,10);

        section(column,"Try the easing");
        LinearLayout demo=card();LinearLayout demoHeader=horizontal();previewValue=heading("1.00×",28);weighted(demoHeader,previewValue);replay=button("Replay");replay.setContentDescription("Replay the simulated zoom transition");demoHeader.addView(replay);add(demo,demoHeader,0);
        previewTarget=text("1× → 5×  •  cubic ease-out",13,MUTED);add(demo,previewTarget,4);
        curve=new CurveView(this,false);curve.setContentDescription("Simulated zoom easing curve");LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(MATCH,dp(150));cp.topMargin=dp(10);demo.addView(curve,cp);
        LinearLayout presets=horizontal();for(int i=0;i<PRESETS.length;i++){
            final int index=i;Button chip=button(LABELS[i]);chip.setTextSize(13);chip.setPadding(dp(2),0,dp(2),0);chip.setContentDescription("Preview "+LABELS[i]+" zoom");
            LinearLayout.LayoutParams pp=new LinearLayout.LayoutParams(0,dp(48),1f);if(i>0)pp.leftMargin=dp(6);presets.addView(chip,pp);choices[i]=chip;chip.setOnClickListener(v->startPreview(simulatedZoom,PRESETS[index]));
        }
        add(demo,presets,12);add(demo,text("Simulation only. Log profiles show intended proportional zoom progress; actual lens transitions may differ.",12,MUTED),12);add(column,demo,10);selectPreviewTarget(5f);
        add(column,text("Force-stop and reopen Camera after saving settings. Stock lens selection, zoom limits and OIS are unchanged.",13,MUTED),22);
        setConnected(false);refreshEditor();
        adaptive.setOnCheckedChangeListener((button,value)->{if(!loading&&settings!=null){saveBoolean(PresetRamp.ADAPTIVE,value);refreshPreviewLabel();}});
        separate.setOnCheckedChangeListener((button,value)->{if(!loading&&settings!=null){if(!value)editingOut=false;saveBoolean(PresetRamp.SEPARATE,value);refreshEditor();refreshPreviewLabel();}});
        profileButton.setOnClickListener(v->{if(settings==null)return;
            new AlertDialog.Builder(this).setTitle("Preset easing profile").setSingleChoiceItems(PresetRamp.LABELS,editCurve().profile,(dialog,which)->{
                dialog.dismiss();if(settings!=null){setEditCurve(editCurve().withProfile(which));saveCurve();refreshEditor();refreshPreviewLabel();}
            }).setNegativeButton("Cancel",null).show();});
        directionButton.setOnClickListener(v->{if(settings!=null&&separate.isChecked()){editingOut=!editingOut;refreshEditor();}});
        resetCurve.setOnClickListener(v->{if(settings!=null){setEditCurve(PresetRamp.Curve.defaults());saveCurve();refreshEditor();refreshPreviewLabel();}});
        enable.setOnCheckedChangeListener((button,value)->{if(!loading&&settings!=null){saveBoolean("enabled_replay_v7",value);updateManualControls(settings!=null);}});
        photoEnable.setOnCheckedChangeListener((button,value)->{if(!loading&&settings!=null){saveBoolean(MotionSmoothing.PHOTO,value);updateManualControls(settings!=null);}});
        photoPreset.setOnCheckedChangeListener((button,value)->{if(!loading&&settings!=null)saveBoolean(MotionSmoothing.PHOTO_PRESET,value);});
        photoSlider.setOnCheckedChangeListener((button,value)->{if(!loading&&settings!=null){saveBoolean(MotionSmoothing.PHOTO_SLIDER,value);updateManualControls(settings!=null);}});
        handoff.setOnCheckedChangeListener((button,value)->{if(!loading&&settings!=null)saveBoolean(MotionSmoothing.HANDOFF,value);});
        lensTiming.setOnCheckedChangeListener((button,value)->{if(!loading&&settings!=null)saveBoolean(MotionSmoothing.LENS_TIMING,value);});
        lensGlide.setOnCheckedChangeListener((button,value)->{if(!loading&&settings!=null)saveBoolean(CinematicMotion.LENS_GLIDE,value);});
        cinemaDuration.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            @Override public void onProgressChanged(SeekBar bar,int value,boolean user){
                int ms=CinematicMotion.MIN+10*value;cinemaDurationText.setText(ms+" ms");refreshPreviewLabel();
                if(user&&!draggingCinema&&!loading&&settings!=null)saveCinemaDuration(ms);
            }
            @Override public void onStartTrackingTouch(SeekBar bar){draggingCinema=true;}
            @Override public void onStopTrackingTouch(SeekBar bar){draggingCinema=false;if(!loading&&settings!=null)saveCinemaDuration(CinematicMotion.MIN+10*bar.getProgress());}
        });
        cinemaReset.setOnClickListener(v->{if(settings!=null){cinemaDuration.setProgress((CinematicMotion.DEFAULT-CinematicMotion.MIN)/10);saveCinemaDuration(CinematicMotion.DEFAULT);}});
        directPreset.setOnCheckedChangeListener((button,value)->{if(!loading&&settings!=null)saveBoolean("direct_preset_v11",value);});
        duration.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            @Override public void onProgressChanged(SeekBar bar,int value,boolean user){durationText.setText((value+120)+" ms");refreshPreviewLabel();if(user&&!draggingDuration&&!loading&&settings!=null)saveDuration(value+120); }
            @Override public void onStartTrackingTouch(SeekBar bar){draggingDuration=true;}
            @Override public void onStopTrackingTouch(SeekBar bar){draggingDuration=false;if(!loading&&settings!=null)saveDuration(bar.getProgress()+120);}
        });
        reset.setOnClickListener(v->{if(settings!=null){duration.setProgress(180);saveDuration(300);}});
        manualSmooth.setOnCheckedChangeListener((button,value)->{
            if(!loading&&settings!=null){saveBoolean(ManualTracking.ENABLED,value);updateManualControls(settings!=null);}
        });
        manualResponse.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            @Override public void onProgressChanged(SeekBar bar,int value,boolean user){
                int ms=ManualTracking.MIN_RESPONSE+10*value;manualResponseText.setText(ms+" ms");
                if(user&&!draggingManual&&!loading&&settings!=null)saveManualResponse(ms);
            }
            @Override public void onStartTrackingTouch(SeekBar bar){draggingManual=true;}
            @Override public void onStopTrackingTouch(SeekBar bar){draggingManual=false;if(!loading&&settings!=null)saveManualResponse(ManualTracking.MIN_RESPONSE+10*bar.getProgress());}
        });
        manualReset.setOnClickListener(v->{if(settings!=null){
            manualResponse.setProgress((ManualTracking.DEFAULT_RESPONSE-ManualTracking.MIN_RESPONSE)/10);
            saveManualResponse(ManualTracking.DEFAULT_RESPONSE);
        }});
        replay.setOnClickListener(v->startPreview(previewFrom,previewTo));
        refreshPreviewLabel();
    }

    private void setConnected(boolean ready){
        enable.setEnabled(ready);directPreset.setEnabled(ready);duration.setEnabled(ready);reset.setEnabled(ready);reset.setAlpha(ready?1f:.5f);
        manualSmooth.setEnabled(ready);photoEnable.setEnabled(ready);handoff.setEnabled(ready);lensTiming.setEnabled(ready);lensGlide.setEnabled(ready);cinemaDuration.setEnabled(ready);cinemaReset.setEnabled(ready);updateManualControls(ready);
        adaptive.setEnabled(ready);separate.setEnabled(ready);profileButton.setEnabled(ready);resetCurve.setEnabled(ready);directionButton.setEnabled(ready&&separate.isChecked());if(!ready&&editorCurve!=null)editorCurve.abortDrag();
    }
    private void updateManualControls(boolean connected){
        photoPreset.setEnabled(connected&&photoEnable.isChecked());photoSlider.setEnabled(connected&&photoEnable.isChecked());
        boolean active=connected&&(manualSmooth.isChecked()||(photoEnable.isChecked()&&photoSlider.isChecked()));
        manualResponse.setEnabled(active);manualReset.setEnabled(active);manualReset.setAlpha(active?1f:.5f);
        manualResponseText.setAlpha(active?1f:.5f);
    }
    private void status(String value,int color){status.setText(value);status.setTextColor(color);}
    private void saveBoolean(String key,boolean value){
        try{settings.edit().putBoolean(key,value).apply();status("●  Vector connected · settings saved",ON);}
        catch(Throwable t){saveFailed();}
    }
    private PresetRamp.Curve readCurve(String prefix){return new PresetRamp.Curve(settings.getInt(prefix+"profile",PresetRamp.CINEMATIC),settings.getInt(prefix+"x1",333),settings.getInt(prefix+"y1",1000),settings.getInt(prefix+"x2",667),settings.getInt(prefix+"y2",1000));}
    private PresetRamp.Curve editCurve(){return editingOut&&separate.isChecked()?outCurve:inCurve;}
    private void setEditCurve(PresetRamp.Curve c){if(editingOut&&separate.isChecked())outCurve=c;else inCurve=c;}
    private void saveCurve(){
        try{String prefix=editingOut&&separate.isChecked()?PresetRamp.OUT:PresetRamp.IN;PresetRamp.Curve c=editCurve();
            settings.edit().putInt(prefix+"profile",c.profile).putInt(prefix+"x1",c.x1).putInt(prefix+"y1",c.y1).putInt(prefix+"x2",c.x2).putInt(prefix+"y2",c.y2).apply();status("●  Vector connected · curve saved",ON);
        }catch(Throwable t){saveFailed();}
    }
    private void refreshEditor(){
        if(editorCurve==null)return;PresetRamp.Curve c=editCurve();profileButton.setText(c.label()+" ▾");
        directionButton.setText(separate.isChecked()?(editingOut?"Zoom-out":"Zoom-in"):"Both directions");
        directionButton.setEnabled(settings!=null&&separate.isChecked());
        String[] desc={"Cubic ease-out · original working curve","Smooth start and finish","Fast start, longer gentle finish","Slow start, accelerating finish","Drag either handle to shape the curve","Constant progress","Soft launch, long deceleration · log zoom progress","Gentle start and stop · log zoom progress","Soft acceleration and a gradual finish · original Vivo-inspired log curve","Responsive acceleration and controlled landing · original Huawei-inspired log curve","Cinema Glide · soft launch, early peak and long braking · log zoom progress"};
        editorSummary.setText(desc[c.profile]+(c.profile==PresetRamp.CUSTOM?String.format(Locale.US,"\nP1 %.2f, %.2f   P2 %.2f, %.2f",c.x1/1000f,c.y1/1000f,c.x2/1000f,c.y2/1000f):""));editorCurve.invalidate();
    }
    private void refreshPreviewLabel(){
        if(curve==null||previewTarget==null||adaptive==null||separate==null)return;
        cancelPreview();shownCurve=PresetRamp.choose(inCurve,outCurve,separate.isChecked(),previewFrom,previewTo);
        int ms=previewTiming(shownCurve,previewFrom,previewTo);
        previewTarget.setText(ratio(previewFrom)+" → "+ratio(previewTo)+"  •  "+shownCurve.label()+"  •  "+ms+" ms");
        // Changing settings cancels only the simulation, never the camera.
        simulatedZoom=previewFrom;previewValue.setText(ratio(simulatedZoom));curve.setProgress(0f);
    }
    private int previewTiming(PresetRamp.Curve c,float from,float to){
        return c.profile==PresetRamp.CINEMA_GLIDE?CinematicMotion.timing(CinematicMotion.MIN+10*cinemaDuration.getProgress(),adaptive.isChecked(),from,to):PresetRamp.timing(duration.getProgress()+120,adaptive.isChecked(),from,to);
    }
    private void saveCinemaDuration(int value){
        try{settings.edit().putInt(CinematicMotion.DURATION,CinematicMotion.clampDuration(value)).apply();status("●  Vector connected · settings saved",ON);}
        catch(Throwable t){saveFailed();}
    }
    private void saveDuration(int value){
        try{settings.edit().putInt("duration_replay_v7",ZoomMath.duration(value)).apply();status("●  Vector connected · settings saved",ON);}
        catch(Throwable t){saveFailed();}
    }
    private void saveManualResponse(int value){
        try{settings.edit().putInt(ManualTracking.RESPONSE,ManualTracking.response(value)).apply();status("●  Vector connected · settings saved",ON);}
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
            manualSmooth.setChecked(settings.getBoolean(ManualTracking.ENABLED,true));
            photoEnable.setChecked(settings.getBoolean(MotionSmoothing.PHOTO,false));
            photoPreset.setChecked(settings.getBoolean(MotionSmoothing.PHOTO_PRESET,true));
            photoSlider.setChecked(settings.getBoolean(MotionSmoothing.PHOTO_SLIDER,true));
            handoff.setChecked(settings.getBoolean(MotionSmoothing.HANDOFF,false));
            lensTiming.setChecked(settings.getBoolean(MotionSmoothing.LENS_TIMING,false));
            lensGlide.setChecked(settings.getBoolean(CinematicMotion.LENS_GLIDE,false));
            cinemaDuration.setProgress(Math.round((CinematicMotion.clampDuration(settings.getInt(CinematicMotion.DURATION,CinematicMotion.DEFAULT))-CinematicMotion.MIN)/10f));
            int manualMs=ManualTracking.response(settings.getInt(ManualTracking.RESPONSE,ManualTracking.DEFAULT_RESPONSE));
            manualResponse.setProgress(Math.round((manualMs-ManualTracking.MIN_RESPONSE)/10f));
            inCurve=readCurve(PresetRamp.IN);outCurve=readCurve(PresetRamp.OUT);
            adaptive.setChecked(settings.getBoolean(PresetRamp.ADAPTIVE,false));separate.setChecked(settings.getBoolean(PresetRamp.SEPARATE,false));if(!separate.isChecked())editingOut=false;
            duration.setProgress(ZoomMath.duration(settings.getInt("duration_replay_v7",300))-120);
            setConnected(true);refreshEditor();refreshPreviewLabel();status("●  Vector settings connected",ON);
        }catch(Throwable t){current=null;settings=null;setConnected(false);status("Framework unavailable · retrying…",OFF);}
        finally{loading=false;}
    }

    private static String ratio(float x){return String.format(Locale.US,"%.2f×",x);}
    private void selectPreviewTarget(float target){
        for(int i=0;i<PRESETS.length;i++){boolean selected=Math.abs(PRESETS[i]-target)<.001f;Button chip=choices[i];chip.setSelected(selected);chip.setTextColor(selected?DARK:ACCENT);chip.setBackground(touchShape(selected?ACCENT:0xff24364a,14,0));}
    }
    private void startPreview(float from,float to){
        cancelPreview();previewFrom=from;previewTo=to;selectPreviewTarget(to);
        final PresetRamp.Curve used=PresetRamp.choose(inCurve,outCurve,separate.isChecked(),from,to);shownCurve=used;
        final int ms=previewTiming(used,from,to);
        previewTarget.setText(ratio(from)+" → "+ratio(to)+"  •  "+used.label()+"  •  "+ms+" ms");
        simulatedZoom=from;previewValue.setText(ratio(from));curve.setProgress(0f);
        if(Math.abs(from-to)<.0001f){curve.setProgress(1f);return;}
        final int generation=previewGeneration;
        ValueAnimator a=ValueAnimator.ofFloat(0f,1f);previewAnimator=a;
        a.setDuration(ms);a.setInterpolator(new LinearInterpolator());
        a.addUpdateListener(frame->{if(generation!=previewGeneration)return;float t=(Float)frame.getAnimatedValue();simulatedZoom=used.previewRatio(from,to,t);previewValue.setText(ratio(simulatedZoom));curve.setProgress(t);
        });a.start();
    }
    private void cancelPreview(){previewGeneration++;if(previewAnimator!=null){previewAnimator.cancel();previewAnimator=null;}}
    @Override protected void onResume(){super.onResume();handler.removeCallbacks(refresh);handler.post(refresh);}
    @Override protected void onPause(){handler.removeCallbacks(refresh);cancelPreview();if(editorCurve!=null)editorCurve.abortDrag();super.onPause();}

    /** Draws the chosen normalized easing curve used by the native preset animator.
     *  The displayed zoom number is an illustrative interpolation, not live camera data. */
    private final class CurveView extends View {
        private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);private final Path path=new Path();private float progress;
        private final boolean editing;private int dragPoint;private PresetRamp.Curve original;
        CurveView(Context context,boolean editing){super(context);this.editing=editing;}
        void abortDrag(){if(dragPoint!=0){if(original!=null)setEditCurve(original);dragPoint=0;original=null;if(getParent()!=null)getParent().requestDisallowInterceptTouchEvent(false);refreshEditor();}}
        @Override public boolean onTouchEvent(MotionEvent event){
            if(!editing||settings==null||editCurve().profile!=PresetRamp.CUSTOM)return super.onTouchEvent(event);
            float left=dp(16),right=getWidth()-dp(16),top=dp(16),bottom=getHeight()-dp(29),w=right-left,h=bottom-top;
            if(w<=0||h<=0)return false;
            PresetRamp.Curve c=editCurve();float x=event.getX(),y=event.getY();
            switch(event.getActionMasked()){
                case MotionEvent.ACTION_DOWN:
                    double d1=Math.hypot(x-(left+w*c.x1/1000f),y-(bottom-h*c.y1/1000f));
                    double d2=Math.hypot(x-(left+w*c.x2/1000f),y-(bottom-h*c.y2/1000f));
                    if(Math.min(d1,d2)>dp(38))return false;
                    original=c;dragPoint=d1<=d2?1:2;getParent().requestDisallowInterceptTouchEvent(true);return true;
                case MotionEvent.ACTION_MOVE:
                    if(dragPoint==0)return false;
                    setEditCurve(c.withPoint(dragPoint,Math.round((x-left)/w*1000),Math.round((bottom-y)/h*1000)));refreshEditor();return true;
                case MotionEvent.ACTION_UP:
                    if(dragPoint==0)return false;
                    setEditCurve(c.withPoint(dragPoint,Math.round((x-left)/w*1000),Math.round((bottom-y)/h*1000)));dragPoint=0;original=null;getParent().requestDisallowInterceptTouchEvent(false);saveCurve();refreshEditor();refreshPreviewLabel();performClick();return true;
                case MotionEvent.ACTION_CANCEL:
                    if(dragPoint==0)return false;abortDrag();return true;
                default:return dragPoint!=0;
            }
        }
        @Override public boolean performClick(){super.performClick();return true;}
        void setProgress(float t){progress=ZoomMath.clamp(t,0f,1f);invalidate();}
        @Override protected void onDraw(Canvas c){
            super.onDraw(c);PresetRamp.Curve active=editing?editCurve():shownCurve;float left=dp(16),right=getWidth()-dp(16),top=dp(16),bottom=getHeight()-dp(29);
            if(right<=left||bottom<=top)return;float w=right-left,h=bottom-top;
            p.setStyle(Paint.Style.FILL);p.setColor(0xff121c2a);c.drawRoundRect(0,0,getWidth(),getHeight(),dp(14),dp(14),p);
            p.setStrokeWidth(dp(1));p.setColor(LINE);for(int i=0;i<=4;i++){float f=i/4f;c.drawLine(left,top+h*f,right,top+h*f,p);c.drawLine(left+w*f,top,left+w*f,bottom,p);}
            path.reset();path.moveTo(left,bottom);for(int i=1;i<=96;i++){float t=i/96f;path.lineTo(left+w*t,bottom-h*active.evaluate(t));}
            path.lineTo(right,bottom);path.close();p.setColor(0x226ee7f0);c.drawPath(path,p);
            path.reset();path.moveTo(left,bottom);for(int i=1;i<=96;i++){float t=i/96f;path.lineTo(left+w*t,bottom-h*active.evaluate(t));}
            p.setColor(ACCENT);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(dp(2.5f));p.setStrokeCap(Paint.Cap.ROUND);c.drawPath(path,p);
            if(editing&&active.profile==PresetRamp.CUSTOM){
                float x1=left+w*active.x1/1000f,y1=bottom-h*active.y1/1000f,x2=left+w*active.x2/1000f,y2=bottom-h*active.y2/1000f;
                p.setStrokeWidth(dp(1));p.setColor(MUTED);c.drawLine(left,bottom,x1,y1,p);c.drawLine(right,top,x2,y2,p);p.setStyle(Paint.Style.FILL);
                p.setColor(TEXT);c.drawCircle(x1,y1,dp(9),p);c.drawCircle(x2,y2,dp(9),p);p.setColor(ACCENT);c.drawCircle(x1,y1,dp(5),p);c.drawCircle(x2,y2,dp(5),p);
            }else if(!editing){float x=left+w*progress,y=bottom-h*active.evaluate(progress);p.setStrokeWidth(dp(1));p.setColor(0x776ee7f0);c.drawLine(x,top,x,bottom,p);p.setStyle(Paint.Style.FILL);p.setColor(ACCENT);c.drawCircle(x,y,dp(4.5f),p);p.setColor(TEXT);c.drawCircle(x,y,dp(2),p);}
            p.setStyle(Paint.Style.FILL);
            p.setTextSize(dp(10));p.setColor(MUTED);p.setTextAlign(Paint.Align.LEFT);c.drawText("Start",left,getHeight()-dp(7),p);p.setTextAlign(Paint.Align.RIGHT);c.drawText("End",right,getHeight()-dp(7),p);
        }
    }
}
