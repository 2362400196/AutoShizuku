package com.shizuku.toolbox;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuRemoteProcess;

/**
 * 兼容回退：当 Shizuku UserService 无法启动时（例如 Android 17 上 Shizuku 13.6 的
 * ServiceStarter 在 LoadedApk.makeApplicationInner 抛空指针而退出），
 * 改为调用 Shizuku 主服务的 newProcess，在 Shizuku 服务的身份（shell / root）下直接启动子进程执行命令。
 *
 * Shizuku API 13.1.5 已将 newProcess 标记为废弃并改为私有，因此这里通过反射调用；
 * 若今后的 Shizuku 版本移除了该事务，调用会抛异常，由上层给出明确错误。
 */
final class RemoteShell {

    private static final String TAG = "RemoteShell";
    private static final String SHELL = "/system/bin/sh";

    private RemoteShell() {
    }

    static final class Run {
        final int exitCode;
        final byte[] stdout;
        final String stderr;
        final boolean timedOut;

        Run(int exitCode, byte[] stdout, String stderr, boolean timedOut) {
            this.exitCode = exitCode;
            this.stdout = stdout == null ? new byte[0] : stdout;
            this.stderr = stderr == null ? "" : stderr;
            this.timedOut = timedOut;
        }
    }

    private static Process newProcess(String[] cmd, String[] env, String dir) throws Exception {
        java.lang.reflect.Method m = Shizuku.class.getDeclaredMethod(
                "newProcess", String[].class, String[].class, String.class);
        m.setAccessible(true);
        return (Process) m.invoke(null, cmd, env, dir);
    }

    /**
     * 启动一个长驻子进程（如 getevent），由调用方自行读取输出流并在结束后 destroy。
     * 与 {@link #run} 不同，这里不做任何读取与等待。
     */
    static Process spawn(String command) throws Exception {
        Process p = newProcess(new String[]{SHELL, "-c", command}, null, null);
        try {
            p.getOutputStream().close();
        } catch (Throwable ignored) {
        }
        return p;
    }

    /**
     * 以 shell 身份执行 `sh -c command`，收集标准输出（原始字节）、标准错误与退出码。
     *
     * @param maxOutBytes 最多保留的标准输出字节数，超出部分继续读取但不保存（避免管道写满阻塞）
     */
    static Run run(String command, int timeoutSec, int maxOutBytes) throws Exception {
        Process p = newProcess(new String[]{SHELL, "-c", command}, null, null);
        boolean finished = false;
        try {
            // 关闭标准输入，避免等待输入的命令（如 cat）一直挂起
            try {
                p.getOutputStream().close();
            } catch (Throwable ignored) {
            }

            final ByteArrayOutputStream outBuf = new ByteArrayOutputStream(Math.min(maxOutBytes, 16 * 1024 * 1024));
            final ByteArrayOutputStream errBuf = new ByteArrayOutputStream(4096);

            Thread outPump = new Thread(() -> pump(p.getInputStream(), outBuf, maxOutBytes), "remote-stdout");
            Thread errPump = new Thread(() -> pump(p.getErrorStream(), errBuf, 8192), "remote-stderr");
            outPump.setDaemon(true);
            errPump.setDaemon(true);
            outPump.start();
            errPump.start();

            finished = waitFor(p, timeoutSec);
            if (!finished) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }

            // 进程结束后再给读取线程一点时间把管道里剩余数据读完
            outPump.join(finished ? 3000 : 500);
            errPump.join(500);

            int exit = -1;
            if (finished) {
                try {
                    exit = p.exitValue();
                } catch (Throwable ignored) {
                }
            }
            String err = new String(errBuf.toByteArray(), StandardCharsets.UTF_8);
            return new Run(exit, outBuf.toByteArray(), err, !finished);
        } finally {
            if (!finished) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static boolean waitFor(Process p, int timeoutSec) throws InterruptedException {
        if (p instanceof ShizukuRemoteProcess) {
            return ((ShizukuRemoteProcess) p).waitForTimeout(timeoutSec, TimeUnit.SECONDS);
        }
        return p.waitFor((long) timeoutSec, TimeUnit.SECONDS);
    }

    private static void pump(InputStream in, ByteArrayOutputStream buf, int maxBytes) {
        byte[] b = new byte[16 * 1024];
        int total = 0;
        try (InputStream s = in) {
            int n;
            while ((n = s.read(b)) != -1) {
                if (total < maxBytes) {
                    int keep = Math.min(n, maxBytes - total);
                    buf.write(b, 0, keep);
                    total += keep;
                }
            }
        } catch (Throwable t) {
            Log.v(TAG, "stream closed: " + t);
        }
    }
}
