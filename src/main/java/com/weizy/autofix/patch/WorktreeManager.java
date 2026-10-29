package com.weizy.autofix.patch;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.gitops.GitCommand;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * autofix 专用 worktree 生命周期(V2.2, 方案决策 7):
 * `git worktree add` 到被治理仓库同级 .autofix-wt/{service}, 与开发者工作区物理隔离。
 *
 * 一切修复动作(应用补丁/编译/测试/提交)都发生在 worktree 里——主仓库工作副本
 * 全程只读。失败直接 remove, 零残留; 这是"不污染开发者 git status"的结构性保证,
 * 不靠约定靠物理隔离。
 *
 * worktree 用 detached HEAD(基于 origin/master): 分支创建是 GitBranchOperator 的职责,
 * 在审查通过之后才发生——审查不通过的补丁连分支都不该存在。
 */
@Slf4j
@Component
public class WorktreeManager {

    private final AutoFixProperties props;

    public WorktreeManager(AutoFixProperties props) {
        this.props = props;
    }

    /** worktree 路径: 默认 {repo}/../.autofix-wt/{service}; patch.worktree-root 可整体迁移 */
    public Path worktreePath(String service, Path repoPath) {
        String root = props.getPatch().getWorktreeRoot();
        if (root != null && !root.isBlank()) {
            return Path.of(root, service);
        }
        return repoPath.toAbsolutePath().getParent().resolve(".autofix-wt").resolve(service);
    }

    /**
     * 确保一个基于 origin/master 的干净 worktree。
     * 已存在(上个工单残留)先强删: 基线必须与本次 fetch 的一致, 复用旧 worktree
     * 会让"补丁基于上周的 master"这种错位悄悄发生。
     *
     * fetch 失败(网络/凭证)降级用本地已有 origin/master——不新鲜但可用,
     * 报告里的 commit 日期会暴露这一点; 本地连引用都没有才硬失败。
     */
    public Path ensure(String service, Path repoPath) {
        remove(service, repoPath);
        fetch(repoPath);
        String base = resolveBase(repoPath);
        Path wt = worktreePath(service, repoPath);
        GitCommand.Out out = GitCommand.run(repoPath, props.getPatch().getGitTimeoutSeconds(),
                "worktree", "add", "--detach", wt.toString(), base);
        if (!out.ok()) {
            throw new IllegalStateException("worktree 创建失败(" + base + "): "
                    + PatchGenerator.firstLines(out.tail(), 3));
        }
        log.info("worktree 就绪: {} @ {}", wt, base);
        return wt;
    }

    /** 主仓库 fetch origin(不动工作区; 只刷新远端引用) */
    public void fetch(Path repoPath) {
        GitCommand.Out out = GitCommand.run(repoPath, props.getPatch().getGitTimeoutSeconds(),
                "fetch", "origin", "--prune");
        if (!out.ok()) {
            log.warn("git fetch origin 失败(离线/凭证), 降级使用本地引用: {}",
                    PatchGenerator.firstLines(out.tail(), 2));
        }
    }

    /** 基线引用: 优先 origin/master, 次选本地 master, 均无则失败 */
    String resolveBase(Path repoPath) {
        for (String ref : new String[]{"origin/master", "master"}) {
            GitCommand.Out out = GitCommand.run(repoPath, 15, "rev-parse", "--verify", "--quiet", ref);
            if (out.ok()) {
                return ref;
            }
        }
        throw new IllegalStateException("仓库无 master/origin/master 引用, 无法建立补丁基线: " + repoPath);
    }

    /**
     * 审查修订循环用: 回到干净基线(丢弃已应用的补丁), 供重新应用修订版。
     * checkout -- . 只还原已跟踪文件, clean -fd 清补丁可能新建的文件;
     * 两步都跑才是真干净(只跑前者, 新文件残留会让下一轮 apply 失败)。
     */
    public boolean reset(Path worktree) {
        GitCommand.Out co = GitCommand.run(worktree, 30, "checkout", "--", ".");
        GitCommand.Out clean = GitCommand.run(worktree, 30, "clean", "-fd");
        if (!co.ok() || !clean.ok()) {
            log.error("worktree 重置失败: {} / {}", co.tail(), clean.tail());
            return false;
        }
        return true;
    }

    /** 强删 worktree(失败/收尾/重建前); 目录残留时兜底手动删 */
    public void remove(String service, Path repoPath) {
        Path wt = worktreePath(service, repoPath);
        if (!Files.exists(wt)) {
            return;
        }
        GitCommand.Out out = GitCommand.run(repoPath, 60, "worktree", "remove", "--force", wt.toString());
        if (!out.ok()) {
            log.warn("worktree remove 失败, 手动清目录: {}", PatchGenerator.firstLines(out.tail(), 2));
            deleteRecursively(wt);
            // 目录删了但 git 的 worktree 元数据还在, prune 掉防止下次 add 报 "already exists"
            GitCommand.run(repoPath, 30, "worktree", "prune");
        }
    }

    private void deleteRecursively(Path dir) {
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException ignored) {
                    // 兜底清理, 删不掉的下次 remove --force 再试
                }
            });
        } catch (IOException ex) {
            log.warn("worktree 目录手动清理失败 {}: {}", dir, ex.getMessage());
        }
    }
}
