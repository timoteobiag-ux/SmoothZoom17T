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
    private Switch enable,directPreset;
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
        TextView title=text("Xiaomi Smooth Zoom by_Timo",30,ink);column.addView(title);
        TextView subtitle=text("Camera 6.7.000480.0 · v0.11 camera-track beta",14,accent);column.addView(subtitle);
        status=text("Waiting for Vector framework…",16,ink);status.setPadding(0,dp(28),0,dp(12));column.addView(status);
        enable=new Switch(this);enable.setText("Smooth video zoom");enable.setTextSize(19);enable.setTextColor(ink);
        enable.setEnabled(false);column.addView(enable);
        TextView note=text("Off = stock zoom. On = eased video zoom. Manual zoom retains its existing smoothing.",14,ink);
        note.setPadding(0,dp(6),0,dp(24));column.addView(note);
        directPreset=new Switch(this);directPreset.setText("Direct preset easing");directPreset.setTextSize(18);directPreset.setTextColor(ink);
        directPreset.setEnabled(false);column.addView(directPreset);
        TextView presetNote=text("On = clear the fixed camera target hint during preset starts, keeping the eased frame-by-frame requests. Off = v0.10 preset behavior.",14,ink);
        presetNote.setPadding(0,dp(6),0,dp(24));column.addView(presetNote);
        durationText=text("Transition 300 ms",18,ink);column.addView(durationText);
        duration=new SeekBar(this);duration.setMax(380);duration.setProgress(180);duration.setEnabled(false);column.addView(duration);
        column.addView(text("120 ms  —  500 ms",14,accent));
        TextView other=text("\nStock zoom limits, OIS and lens selection are unchanged. Camera scope only. Force-stop Camera after changing settings.\n\nIn logs, look for V11_TARGET_HINT / V11_TARGET_APPLY / V11_REQUEST / V11_RESULT. Result metadata is not measured optical magnification.",15,ink);
        column.addView(other);
        enable.setOnCheckedChangeListener((button,value)->{
            if(!loading && settings!=null) save("enabled_replay_v7",value);
        });
        directPreset.setOnCheckedChangeListener((button,value)->{
            if(!loading && settings!=null)save("direct_preset_v11",value);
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
        if(s==null){current=null;settings=null;enable.setEnabled(false);directPreset.setEnabled(false);duration.setEnabled(false);status.setText("Enable Xiaomi Smooth Zoom by_Timo in Vector first.");return;}
        try{
            settings=s.getRemotePreferences("settings");current=s;
            loading=true;enable.setChecked(settings.getBoolean("enabled_replay_v7",false));
            directPreset.setChecked(settings.getBoolean("direct_preset_v11",true));
            duration.setProgress(ZoomMath.duration(settings.getInt("duration_replay_v7",300))-120);
            enable.setEnabled(true);directPreset.setEnabled(true);duration.setEnabled(true);status.setText("Framework settings connected.");
        }catch(Throwable t){status.setText("Framework unavailable: "+t.getClass().getSimpleName());settings=null;enable.setEnabled(false);directPreset.setEnabled(false);duration.setEnabled(false);}
        finally{loading=false;}
    }
    @Override protected void onResume(){super.onResume();handler.post(refresh);}
    @Override protected void onPause(){handler.removeCallbacks(refresh);super.onPause();}
}
