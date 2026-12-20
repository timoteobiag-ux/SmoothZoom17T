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
        TextView subtitle=text("Camera 6.7.000480.0 · v0.5 native beta",14,accent);column.addView(subtitle);
        status=text("Waiting for Vector framework…",16,ink);status.setPadding(0,dp(28),0,dp(12));column.addView(status);
        enable=new Switch(this);enable.setText("Native zoom easing (experimental)");enable.setTextSize(19);enable.setTextColor(ink);
        enable.setEnabled(false);column.addView(enable);
        TextView note=text("On = retime the stock zoom animator. Off = stock behavior. This beta starts disabled. For a visible test use 1000 ms.",14,ink);
        note.setPadding(0,dp(6),0,dp(24));column.addView(note);
        durationText=text("Transition 500 ms",18,ink);column.addView(durationText);
        duration=new SeekBar(this);duration.setMax(1080);duration.setProgress(380);duration.setEnabled(false);column.addView(duration);
        column.addView(text("120 ms  —  1200 ms",14,accent));
        TextView other=text("\nNo extra zoom commands. Stock zoom limits, OIS and lens selection are not overridden. Reopen Camera after changing settings.\n\nDiagnostic trace: smoothzoom17t-debug.txt. Look for PACKAGE_READY, PATH_ENTER, DURATION_APPLIED or NATIVE_APPLIED.",15,ink);
        column.addView(other);
        enable.setOnCheckedChangeListener((button,value)->{
            if(!loading && settings!=null) save("enabled_native_v5",value);
        });
        duration.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            @Override public void onProgressChanged(SeekBar bar,int value,boolean user){durationText.setText("Transition "+(value+120)+" ms");}
            @Override public void onStartTrackingTouch(SeekBar bar){}
            @Override public void onStopTrackingTouch(SeekBar bar){
                if(settings!=null)try{settings.edit().putInt("duration_v5",bar.getProgress()+120).apply();}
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
            loading=true;enable.setChecked(settings.getBoolean("enabled_native_v5",false));
            duration.setProgress(Math.max(120, Math.min(1200, settings.getInt("duration_v5",500)))-120);
            enable.setEnabled(true);duration.setEnabled(true);status.setText("Framework settings connected.");
        }catch(Throwable t){status.setText("Framework unavailable: "+t.getClass().getSimpleName());settings=null;enable.setEnabled(false);duration.setEnabled(false);}
        finally{loading=false;}
    }
    @Override protected void onResume(){super.onResume();handler.post(refresh);}
    @Override protected void onPause(){handler.removeCallbacks(refresh);super.onPause();}
}
