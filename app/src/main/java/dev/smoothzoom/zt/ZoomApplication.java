package dev.smoothzoom.zt;

import android.app.Application;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

public class ZoomApplication extends Application {
    public volatile XposedService service;
    @Override public void onCreate(){
        super.onCreate();
        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener(){
            @Override public void onServiceBind(XposedService s){service=s;}
            @Override public void onServiceDied(XposedService s){if(service==s)service=null;}
        });
    }
}
