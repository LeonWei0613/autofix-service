package com.weizy.autofix.common;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 通用进程执行器: git 与 mvn 共用(超时强杀/异步读流防死锁/输出截断保尾部)。
 *
 * 抽出来的原因: CompileGate 与 GitCommand 原本各写一份几乎相同的进程管理,
 * 区别只有命令名与环境覆盖(JAVA_HOME)——两份实现迟早一份修了 bug 另一份没修。
 *
 * 环境默认全量继承(GIT_SSH_COMMAND/凭证助手/Maven 私服配置都必须生效),
 * env 只做**覆盖**不做替换。
 */
public final class ProcessRunner {

    /** 单命令输出上限(字符): mvn 编译输出可达数 MB, 全量持有会内存失控; 丢头部保尾部(错误摘要在尾部) */
    private static final int OUT_LIMIT = 200_000;

    public static final int EXIT_TIMEOUT = -1;
    /** 读流/等待被中断(线程 interrupt) */
    public static final int EXIT_INTERRUPTED = -2;
    /** 进程根本没起成: 命令不存在(mvn/git 未装)或工作目录不存在 */
    public static final int EXIT_LAUNCH_FAILED = -3;

    private ProcessRunner() {
    }

    public record Out(int exit, String stdout, String stderr) {

        public boolean ok() {
            return exit == 0;
        }

        public String tail() {
            String s = (stdout == null ? "" : stdout) + (stderr == null ? "" : stderr);
            return s.isBlank() ? "(无输出)" : s;
        }

        /**
         * 命令根本没跑成(超时/中断/未装), 与"跑了但退出码非 0"是两回事。
         * 前者意味着调用方的判据失效(不能据此判定补丁好坏), 后者才是真实结果。
         * 负数均为本类自定的哨兵值, 真实进程退出码不会是负数。
         */
        public boolean notExecuted() {
            return exit < 0;
        }
    }

    public static Out run(Path dir, Map<String, String> envOverride, String stdin,
                          long timeoutSeconds, String... cmd) {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (dir != null) {
            pb.directory(dir.toFile());
        }
        if (envOverride != null) {
            pb.environment().putAll(envOverride);
        }
        try {
            Process p = pb.start();
            if (stdin != null) {
                try (OutputStream os = p.getOutputStream()) {
                    os.write(stdin.getBytes(StandardCharsets.UTF_8));
                }
            } else {
                p.getOutputStream().close();
            }
            StringBuilder out = readAsync(p.getInputStream());
            StringBuilder err = readAsync(p.getErrorStream());
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                p.waitFor(5, TimeUnit.SECONDS);
                return new Out(EXIT_TIMEOUT, truncate(out),
                        "命令超时(>" + timeoutSeconds + "s): " + String.join(" ", cmd));
            }
            return new Out(p.exitValue(), truncate(out), truncate(err));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new Out(EXIT_INTERRUPTED, "", "执行被中断: " + ex.getMessage());
        } catch (Exception ex) {
            // 命令不存在(mvn/git 未装)/目录不存在都落这里, 调用方按"这一步不可用"降级
            return new Out(EXIT_LAUNCH_FAILED, "", "命令执行失败: " + ex.getMessage());
        }
    }

    /** 异步读流防死锁: 进程缓冲区写满而没人读另一路流时, waitFor 永远不返回 */
    private static StringBuilder readAsync(java.io.InputStream is) {
        StringBuilder sb = new StringBuilder();
        Thread t = new Thread(() -> {
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            } catch (Exception ignored) {
                // 进程被强杀时流关闭异常是预期, 不影响已读内容
            }
        }, "proc-out-reader");
        t.setDaemon(true);
        t.start();
        return sb;
    }

    private static String truncate(StringBuilder sb) {
        if (sb.length() <= OUT_LIMIT) {
            return sb.toString();
        }
        return "..." + sb.substring(sb.length() - OUT_LIMIT);
    }
}
