package com.weizy.autofix.gitops;

import com.weizy.autofix.common.ProcessRunner;

import java.nio.file.Path;

/**
 * git 命令执行封装: 补丁预校验/应用、worktree、分支、push 全走这里。
 *
 * 进程管理(超时强杀/异步读流/输出截断)统一在 ProcessRunner——mvn 与 git
 * 的进程坑完全同构, 各写一份迟早一份修了 bug 另一份没修。
 */
public final class GitCommand {

    private GitCommand() {
    }

    /** 兼容既有调用点的类型别名 */
    public record Out(int exit, String stdout, String stderr) {

        public boolean ok() {
            return exit == 0;
        }

        public String tail() {
            String s = (stdout == null ? "" : stdout) + (stderr == null ? "" : stderr);
            return s.isBlank() ? "(无输出)" : s;
        }
    }

    private static Out of(ProcessRunner.Out o) {
        return new Out(o.exit(), o.stdout(), o.stderr());
    }

    public static Out run(Path dir, long timeoutSeconds, String... args) {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        return of(ProcessRunner.run(dir, null, null, timeoutSeconds, cmd));
    }

    /** 带 stdin 的执行(git apply 的补丁文本走 stdin, 不落临时文件) */
    public static Out runStdin(Path dir, String stdin, long timeoutSeconds, String... args) {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        return of(ProcessRunner.run(dir, null, stdin, timeoutSeconds, cmd));
    }
}
