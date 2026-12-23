package com.shizuku.toolbox.service;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.system.Os;

import androidx.annotation.Keep;

import com.shizuku.toolbox.IShellService;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 由 Shizuku 在独立进程中实例化的 UserService。
 * 该进程的 uid 为 shell（2000）或 root（0），因此可以直接执行高权限命令。
 *
 * 注意：此进程不是正常的 Android 应用进程，Context、ContentResolver 等大多不可用。
 */
public class ShellUserService extends IShellService.Stub {

    private static final int MAX_OUTPUT = 120_000;

    /** 用于延迟关闭服务端已返回给客户端的管道读端，避免 fd 泄漏 */
    private static final ScheduledExecutorService PIPE_CLOSER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "pipe-closer");
        t.setDaemon(true);
        return t;
    });

    @Keep
    public ShellUserService() {
    }

    /** Shizuku API v13 起会优先使用带 Context 的构造方法 */
    @Keep
    public ShellUserService(Context context) {
    }

    @Override
    public String exec(String command, int timeoutSec) throws RemoteException {
        if (command == null || command.trim().isEmpty()) {
            return header(0, false);
        }

        Process process = null;
        final StringBuilder out = new StringBuilder();
        boolean finished = false;
        boolean timedOut = false;
        int exitCode = -1;

        try {
            ProcessBuilder pb = new ProcessBuilder("sh", "-c", command);
            pb.redirectErrorStream(true);

            process = pb.start();
            final Process p = process;

            Thread reader = new Thread(() -> {
                char[] buf = new char[4096];
                int n;
                try (Reader r = new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)) {
                    while ((n = r.read(buf)) != -1) {
                        synchronized (out) {
                            if (out.length() < MAX_OUTPUT) {
                                out.append(buf, 0, Math.min(n, MAX_OUTPUT - out.length()));
                            }
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "shell-output");
            reader.setDaemon(true);
            reader.start();

            int timeout = timeoutSec > 0 ? timeoutSec : 20;
            finished = process.waitFor(timeout, TimeUnit.SECONDS);
            if (!finished) {
                timedOut = true;
                process.destroyForcibly();
                process.waitFor(1, TimeUnit.SECONDS);
            }
            reader.join(1000);

            if (finished) {
                exitCode = process.exitValue();
            }
        } catch (Throwable t) {
            return header(-1, false) + "执行异常：" + t + "\n";
        } finally {
            if (process != null) {
                process.destroy();
            }
        }

        synchronized (out) {
            StringBuilder result = new StringBuilder(header(exitCode, timedOut));
            result.append(out);
            if (out.length() >= MAX_OUTPUT) {
                result.append("\n…（输出过长，已截断）");
            }
            return result.toString();
        }
    }

    @Override
    public ParcelFileDescriptor screenshot() throws RemoteException {
        final ParcelFileDescriptor[] pipe;
        try {
            pipe = ParcelFileDescriptor.createPipe();
        } catch (IOException e) {
            throw new RemoteException("createPipe failed: " + e);
        }
        final ParcelFileDescriptor readSide = pipe[0];
        final ParcelFileDescriptor writeSide = pipe[1];

        final Process process;
        try {
            process = new ProcessBuilder("sh", "-c", "screencap -p").start();
        } catch (Throwable t) {
            closeQuietly(readSide);
            closeQuietly(writeSide);
            throw new RemoteException("start screencap failed: " + t);
        }

        Thread pump = new Thread(() -> {
            try (ParcelFileDescriptor.AutoCloseOutputStream out =
                         new ParcelFileDescriptor.AutoCloseOutputStream(writeSide);
                 InputStream in = process.getInputStream()) {
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                out.flush();
            } catch (IOException ignored) {
            } finally {
                try {
                    process.waitFor(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                } finally {
                    process.destroy();
                }
            }
        }, "screencap-pump");
        pump.setDaemon(true);
        pump.start();

        // 事务返回时 Binder 会把 fd 复制给客户端，稍后关闭服务端这一份，避免 fd 泄漏
        PIPE_CLOSER.schedule(() -> closeQuietly(readSide), 2, TimeUnit.SECONDS);
        return readSide;
    }

    @Override
    public String getIdentity() {
        String context = "?";
        try {
            context = new String(Files.readAllBytes(Paths.get("/proc/self/attr/current")),
                    StandardCharsets.UTF_8).trim();
        } catch (Throwable ignored) {
        }
        return "pid=" + Os.getpid()
                + ", uid=" + Os.getuid()
                + ", euid=" + Os.geteuid()
                + ", context=" + context;
    }

    @Override
    public void exit() {
        destroy();
    }

    /** Shizuku 保留的销毁方法 */
    @Keep
    @Override
    public void destroy() {
        System.exit(0);
    }

    private static String header(int exitCode, boolean timedOut) {
        return "__EXIT__:" + exitCode + ":" + (timedOut ? "1" : "0") + "\n";
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
