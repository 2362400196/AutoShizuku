package com.shizuku.toolbox;

import android.app.Application;

import com.shizuku.toolbox.util.ImeGuard;

public class App extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        ShizukuState.init(this);
        // 若上次进程在「虚拟屏输入临时屏蔽主屏输入法」期间退出，启动后自动恢复输入法
        ImeGuard.recoverIfNeeded(this);
    }
}
