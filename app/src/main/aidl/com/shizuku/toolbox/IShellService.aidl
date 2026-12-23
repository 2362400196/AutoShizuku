package com.shizuku.toolbox;

import android.os.ParcelFileDescriptor;

/**
 * UserService 远程接口。
 * 运行在由 Shizuku 启动的独立进程中（uid 为 adb shell 的 2000 或 root 的 0）。
 */
interface IShellService {
    /** Shizuku 保留的销毁方法，transaction code 固定为 16777114 */
    void destroy() = 16777114;

    /** 执行 shell 命令，返回 "__EXIT__:<code>:<timedOut>\n<output>" */
    String exec(String command, int timeoutSec) = 1;

    /** 返回服务进程的身份信息（pid / uid / euid / SELinux 上下文） */
    String getIdentity() = 2;

    /** 主动退出服务进程 */
    void exit() = 3;

    /** 执行 screencap -p，返回 PNG 数据流的读端（调用方读取后需关闭） */
    ParcelFileDescriptor screenshot() = 4;
}
