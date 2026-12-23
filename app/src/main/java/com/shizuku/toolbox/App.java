package com.shizuku.toolbox;

import android.app.Application;

public class App extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        ShizukuState.init(this);
    }
}
