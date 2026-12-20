package dev.smoothzoom.zt;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.ScrollView;
import io.github.libxposed.service.XposedService;

/** Separate settings activity, no privileged permissions and no direct camera access. */
public final class SettingsActivity extends Activity {
    private final Handler handler=new Handler(Looper.getMainLooper());
    private XposedService current;
    private SharedPreferences settings;
    private TextView status,durationText;
    private Switch enable;
    private SeekBar duration;
    private boolean loading;
    private final Runnable refresh=new Runnable(){
        @Override public void run(){connect();handler.postDelayed(this,1000);}
    };
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private TextView text(String value,int size,int color){
        TextView v=new TextView(this);v.setText(value);v.setTextSize(size);v.setTextColor(color);return v;
    }
    @Override public void onCreate(Bundle b){
        super.onCreate(b);
        int ink=Color.rgb(25,42,54), accent=Color.rgb(0,104,111);
        ScrollView scroll=new ScrollView(this);
        LinearLayout column=new LinearLayout(this);column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(24),dp(48),dp(24),dp(28));column.setBackgroundColor(Color.rgb(241,247,247));
        scroll.addView(column);setContentView(scroll);
        TextView title=text("SmoothZoom 17T",30,ink);column.addView(title);
        TextView subtitle=text("Camera 6.7.000480.0 · v0.9 preset-strip beta",14,accent);column.addView(subtitle);
        status=text("Waiting for Vector framework…",16,ink);status.setPadding(0,dp(28),0,dp(12));column.addView(status);
        enable=new Switch(this);enable.setText("Smooth video zoom");enable.setTextSize(19);enable.setTextColor(ink);
        enable.setEnabled(false);column.addView(enable);
        TextView note=text("Off = observe-only diagnostics. Turn on to use v0.7 easing with frame-synchronized preset transitions, including the numbered zoom buttons.",14,ink);
        note.setPadding(0,dp(6),0,dp(24));column.addView(note);
        durationText=text("Transition 300 ms",18,ink);column.addView(durationText);
        duration=new SeekBar(this);duration.setMax(380);duration.setProgress(180);duration.setEnabled(false);column.addView(duration);
        column.addView(text("120 ms  —  500 ms",14,accent));
        TextView other=text("\nStock zoom limits, OIS and lens selection are unchanged. Camera scope only. Force-stop Camera after changing settings.\n\nIn Vector logs, look for SmoothZoom17T and V9_PRESET / V9_STEP / V9_DONE.",15,ink);
        column.addView(other);
        enable.setOnCheckedChangeListener((button,value)->{
            if(!loading && settings!=null) save("enabled_replay_v7",value);
        });
        duration.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            @Override public void onProgressChanged(SeekBar bar,int value,boolean user){durationText.setText("Transition "+(value+120)+" ms");}
            @Override public void onStartTrackingTouch(SeekBar bar){}
            @Override public void onStopTrackingTouch(SeekBar bar){
                if(settings!=null)try{settings.edit().putInt("duration_replay_v7",bar.getProgress()+120).apply();}
                catch(Throwable t){status.setText("Could not save duration: "+t.getClass().getSimpleName());}
            }
        });
    }
    private void save(String k,boolean v){
        try{settings.edit().putBoolean(k,v).apply();}
        catch(Throwable t){status.setText("Could not save: "+t.getClass().getSimpleName());}
    }
    private void connect(){
        XposedService s=((ZoomApplication)getApplication()).service;
        if(s==current && settings!=null)return;
        if(s==null){current=null;settings=null;enable.setEnabled(false);duration.setEnabled(false);status.setText("Enable SmoothZoom 17T in Vector first.");return;}
        try{
            settings=s.getRemotePreferences("settings");current=s;
            loading=true;enable.setChecked(settings.getBoolean("enabled_replay_v7",false));
            duration.setProgress(ZoomMath.duration(settings.getInt("duration_replay_v7",300))-120);
            enable.setEnabled(true);duration.setEnabled(true);status.setText("Framework settings connected.");
        }catch(Throwable t){status.setText("Framework unavailable: "+t.getClass().getSimpleName());settings=null;enable.setEnabled(false);duration.setEnabled(false);}
        finally{loading=false;}
    }
    @Override protected void onResume(){super.onResume();handler.post(refresh);}
    @Override protected void onPause(){handler.removeCallbacks(refresh);super.onPause();}
}
