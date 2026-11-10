package com.weizy.autofix.patch;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.gitops.GitCommand;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

/**
 * autofix 专用 worktree 生命周期(V2.2, 方案决策 7):
 * `git worktree add` 到被治理仓库同级 .autofix-wt/{service}-{afNo}-{runId},
 * 与开发者工作区物理隔离。
 *
 * 一切修复动作(应用补丁/编译/测试/提交)都发生在 worktree 里——主仓库工作副本
 * 全程只读。失败直接 remove, 零残留; 这是"不污染开发者 git status"的结构性保证,
 * 不靠约定靠物理隔离。
 *
 * worktree 用 detached HEAD(基于 origin/master): 分支创建是 GitBranchOperator 的职责,
 * 在审查通过之后才发生——审查不通过的补丁连分支都不该存在。
 *
 * 路径为何带 afNo 与 runId(2026-11-09 改, 事故驱动):
 * 旧实现路径是 .autofix-wt/{service}, 且 ensure() 开头无条件 remove(service, repoPath)
 * "清掉上个工单的残留"。同一 service 的两条链路并发时(定时流水线 vs 手工回放),
 * 后启动的那次会把**先启动那次正在用**的 worktree 删掉。当天实测时间线:
 * 15:04:41 scheduling-1 建好 worktree → 15:04:54 io-18090-exec-3 报
 * "worktree remove 失败, 手动清目录: Directory not empty" 并强删 → 15:04:55 自己再 add
 * 撞 already exists 判 ABORTED, 而 15:05:26 scheduling-1 仍在被删的目录上产出了 patched=1。
 * 两条链路各自都"没错", 错在路径按 service 派生让它们必然相撞。
 * 修法是把互斥做进路径本身: 每次 ensure 生成唯一目录, 谁也不会踩谁;
 * remove 只接受调用方自己拿到的 Path, **结构上就无法删别人的 worktree**。
 *
 * 为何不做基于时间的 stale 自动清扫:
 * 因为上面那次事故的直接凶手就是"自动清理"(remove 失败后 deleteRecursively 兜底强删)。
 * 再加一套按 mtime 判老的清扫, 等于把同一类误删换个触发条件重犯一次
 * (审查一轮可以跑 7 分钟以上, 任何固定阈值都可能砍掉活着的 worktree)。
 * 残留只 WARN 列出并打印确切的清理命令, 由人决定。
 */
@Slf4j
@Component
public class WorktreeManager {

    /**
     * 每个被治理仓库一把锁。只包住 git worktree 元数据命令(add/remove/prune, 亚秒级),
     * 不包整条补丁链路——否则不同工单会被串行化, 白丢并发能力。
     * 锁解决的是"两个线程同时改同一仓库的 .git/worktrees 元数据";
     * 目录本身靠唯一路径隔离, 不需要锁。
     */
    private final ConcurrentHashMap<Path, Object> repoLocks = new ConcurrentHashMap<>();

    /** 本进程活跃 worktree; 用来区分"别人正在用"与"真残留", 避免巡检报假警 */
    private final Set<Path> active = ConcurrentHashMap.newKeySet();

    private final AutoFixProperties props;

    public WorktreeManager(AutoFixProperties props) {
        this.props = props;
    }

    /** worktree 根目录: 默认 {repo}/../.autofix-wt; patch.worktree-root 可整体迁移 */
    public Path worktreeRoot(Path repoPath) {
        String root = props.getPatch().getWorktreeRoot();
        if (root != null && !root.isBlank()) {
            return Path.of(root);
        }
        return repoPath.toAbsolutePath().getParent().resolve(".autofix-wt");
    }

    /**
     * 为本次运行生成唯一 worktree 路径: {root}/{service}-{afNo}-{runId}。
     * runId 是随机 hex, 保证同一工单重跑(回放)也不会与上一次的目录同名。
     * service/afNo 都过 safe(): 它们分别来自日志 logstore 名与台账, 是外部输入。
     */
    public Path newPath(String service, String afNo, Path repoPath) {
        return worktreeRoot(repoPath).resolve(safe(service) + "-" + safe(afNo) + "-" + runId());
    }

    /**
     * 按 service+afNo 反查已存在的 worktree(full 模式成功后保留给人工重验的那一个)。
     * 路径带了随机 runId 就无法再拼出来, 只能前缀扫; 这也是旧 worktreePath(service,..)
     * 该退休的第二个理由——它把"能拼出路径"当成了"能拿它做收尾删除"的依据。
     */
    public Optional<Path> findExisting(String service, String afNo, Path repoPath) {
        Path root = worktreeRoot(repoPath);
        if (!Files.isDirectory(root)) {
            return Optional.empty();
        }
        String prefix = safe(service) + "-" + safe(afNo) + "-";
        try (Stream<Path> s = Files.list(root)) {
            List<Path> hits = s.filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().startsWith(prefix))
                    .sorted().toList();
            if (hits.isEmpty()) {
                return Optional.empty();
            }
            if (hits.size() > 1) {
                // 同一工单多个残留: runId 无时间语义, 只能取字典序第一个, 但要说清还剩几个
                log.warn("worktree 反查 {} 命中 {} 个, 取 {}; 其余请人工确认后清理",
                        prefix, hits.size(), hits.get(0).getFileName());
            }
            return Optional.of(hits.get(0));
        } catch (IOException ex) {
            log.warn("worktree 反查失败 {}: {}", root, ex.getMessage());
            return Optional.empty();
        }
    }

    /** 8 位随机 hex; 只为区分同 service 同 afNo 的并发/重跑, 无时间语义 */
    private static String runId() {
        return String.format("%08x", ThreadLocalRandom.current().nextInt());
    }

    /**
     * 滤掉路径分隔符等非法字符: 畔形值最多变成一个奇怪的目录名, 不能逃出 worktree root。
     * 每个段固定带 -{afNo}-{runId} 后缀, 所以也不会退化成 ".." 这种相对段。
     */
    private static String safe(String s) {
        if (s == null || s.isBlank()) {
            return "unknown";
        }
        String cleaned = s.replaceAll("[^A-Za-z0-9._-]", "_");
        return cleaned.isBlank() ? "unknown" : cleaned;
    }

    private Object lockFor(Path repoPath) {
        return repoLocks.computeIfAbsent(repoPath.toAbsolutePath().normalize(), p -> new Object());
    }

    /**
     * 建一个基于 origin/master 的干净 worktree 并返回其路径。
     *
     * 路径唯一 ⇒ 不需要"先删旧的": 旧实现开头那句 remove(service, repoPath)
     * 正是并发误删的源头。基线仍然每次重新 fetch, 不会复用陈旧目录——
     * 唯一路径天然保证了这一点, 不必靠删东西来保证。
     *
     * fetch 失败(网络/凭证)降级用本地已有 origin/master——不新鲜但可用,
     * 报告里的 commit 日期会暴露这一点; 本地连引用都没有才硬失败。
     */
    public Path ensure(String service, String afNo, Path repoPath) {
        fetch(repoPath);
        String base = resolveBase(repoPath);
        Path wt = newPath(service, afNo, repoPath);
        synchronized (lockFor(repoPath)) {
            try {
                // 不依赖 git 自己建多级父目录(不同 git 版本行为不一致), 显式建好
                Files.createDirectories(worktreeRoot(repoPath));
            } catch (IOException ex) {
                throw new IllegalStateException("worktree 根目录创建失败: " + ex.getMessage(), ex);
            }
            GitCommand.Out out = GitCommand.run(repoPath, props.getPatch().getGitTimeoutSeconds(),
                    "worktree", "add", "--detach", wt.toString(), base);
            if (!out.ok()) {
                String tail = PatchGenerator.firstLines(out.tail(), 3);
                // already exists 在唯一路径方案下几乎不该出现; 真出现只可能是外部残留
                // 或 runId 撞车。明确标出来, 免得又被人当成"补丁/模型的问题"去查
                // (2026-11-09 那次 ABORTED 的 note 就完全看不出是并发)
                if (tail.contains("already exists")) {
                    tail = tail + " (疑似并发冲突或外部残留目录, 非补丁问题)";
                }
                throw new IllegalStateException("worktree 创建失败(" + base + "): " + tail);
            }
            active.add(wt.toAbsolutePath().normalize());
        }
        warnLeftovers(repoPath);
        log.info("worktree 就绪: {} @ {}", wt, base);
        return wt;
    }

    /**
     * 列出磁盘上不属于本进程任何活跃运行的 worktree 目录(进程重启前的残留会落在这里)。
     * 只 WARN + 打印确切命令, **不自动删**——理由见类注释。
     * 在 active 里的不报: 那可能正是另一条链路在用的目录, 报了就是假警。
     */
    private void warnLeftovers(Path repoPath) {
        Path root = worktreeRoot(repoPath);
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> s = Files.list(root)) {
            List<String> orphans = s.filter(Files::isDirectory)
                    .map(p -> p.toAbsolutePath().normalize())
                    .filter(p -> !active.contains(p))
                    .map(p -> p.getFileName().toString())
                    .sorted().toList();
            if (!orphans.isEmpty()) {
                log.warn("worktree 根目录下有 {} 个非活跃残留(不影响本次运行, 不自动删): {}; "
                                + "确认无用后手动清理: cd {} && git worktree remove --force <路径> && git worktree prune",
                        orphans.size(), orphans, repoPath);
            }
        } catch (IOException ex) {
            log.debug("worktree 残留巡检失败 {}: {}", root, ex.getMessage());
        }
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

    /**
     * 标记为"本进程有意保留"(full 模式成功后 worktree 留给人工复核补丁原文)。
     * 只为残留巡检不报假警——警告一旦天天误报就会被忽略, 真残留反而看不见了。
     * 不影响任何删除语义: remove 仍只认调用方传入的 Path。
     */
    public void retain(Path worktree) {
        if (worktree != null) {
            active.add(worktree.toAbsolutePath().normalize());
        }
    }

    /**
     * 删除 worktree。**只接受调用方自己从 ensure 拿到的 Path**:
     * 不再按 service 名反推路径, 结构上就无法删到别的运行正在用的目录
     * (旧签名 remove(service, repoPath) 正是 2026-11-09 并发误删的直接手段)。
     *
     * 幂等: 路径为 null、不存在、或已被删过都直接返回, 收尾路径可以无脑调用。
     */
    public void remove(Path worktree, Path repoPath) {
        if (worktree == null) {
            return;
        }
        active.remove(worktree.toAbsolutePath().normalize());
        if (!Files.exists(worktree)) {
            return;
        }
        if (repoPath == null) {
            deleteRecursively(worktree);
            return;
        }
        synchronized (lockFor(repoPath)) {
            GitCommand.Out out = GitCommand.run(repoPath, 60,
                    "worktree", "remove", "--force", worktree.toString());
            if (!out.ok()) {
                log.warn("worktree remove 失败, 手动清目录 {}: {}",
                        worktree, PatchGenerator.firstLines(out.tail(), 2));
                deleteRecursively(worktree);
                // 目录删了但 git 的 worktree 元数据还在, prune 掉防止后续 add 报 already exists
                GitCommand.run(repoPath, 30, "worktree", "prune");
            }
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
