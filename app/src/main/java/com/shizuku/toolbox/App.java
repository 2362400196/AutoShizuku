package com.shizuku.toolbox;

import android.app.Application;
import android.os.Build;

import com.shizuku.toolbox.agent.TrajectoryStore;
import com.shizuku.toolbox.agent.skill.SkillRegistry;
import com.shizuku.toolbox.service.AccessibilityGuard;
import com.shizuku.toolbox.util.ImeGuard;

public class App extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        ShizukuState.init(this);
        // 技能包仓库（Skill 标准 v1）：filesDir/skills，按当前运行时版本与设备 SDK 校验兼容性
        SkillRegistry.init(this, BuildConfig.VERSION_NAME, Build.VERSION.SDK_INT);
        // 把已安装技能包镜像进轨迹库（供 agent_skill_run 查询/统计）；失败不阻断启动
        try {
            TrajectoryStore.init(this);
            TrajectoryStore.get().syncPackages();
        } catch (Throwable ignored) {
        }
        // 无障碍自愈守护：进程一起来就低频巡检，服务被系统关闭/移除后自动恢复
        AccessibilityGuard.ensureRunning(this);
        // 若上次进程在「虚拟屏输入临时屏蔽主屏输入法」期间退出，启动后自动恢复输入法
        ImeGuard.recoverIfNeeded(this);
    }
}
