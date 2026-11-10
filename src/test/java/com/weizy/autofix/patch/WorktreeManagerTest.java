package com.weizy.autofix.patch;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.gitops.GitCommand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * worktree 生命周期的并发隔离测试, 走真实仓库(@TempDir git init)。
 *
 * 钉的是 2026-11-09 那次真实事故: 定时流水线(scheduling-1)与手工回放(io-18090-exec-3)
 * 同时处理同一个 service, 旧实现的路径是 .autofix-wt/{service}——两条链路必然同名,
 * 而 ensure() 开头那句 remove(service, repoPath) 名义上是"清掉上个工单的残留",
 * 实际删掉的是**另一条链路正在用**的目录。日志时间线:
 *   15:04:41 scheduling-1 worktree 就绪
 *   15:04:54 io-18090-exec-3「worktree remove 失败, 手动清目录: Directory not empty」→ 强删
 *   15:04:55 io-18090-exec-3 自己 add 撞 already exists → 判 ABORTED
 *   15:05:26 scheduling-1 在被删的目录上照常产出 patched=1
 * 两边各自都"没错", 错在路径按 service 派生。
 *
 * 修法有两条, 都要有测试钉住:
 * ① 唯一路径({service}-{afNo}-{runId})——让"撞车"在物理上不可能发生;
 * ② remove 只认调用方传入的 Path——即便将来有人又想按名字清目录, 也没有那个 API 可用。
 *
 * 刻意**不测**基于时间的 stale 自动清扫: 该功能不存在, 且不该被加进来。
 * 上面那次事故的直接凶手就是"自动清理"(remove 失败后 deleteRecursively 兜底强删),
 * 审查一轮可以跑 7 分钟以上, 任何固定 mtime 阈值都可能砍掉活着的 worktree。
 * 残留只 WARN 列出 + 打印清理命令, 由人决定。
 */
class WorktreeManagerTest {

    private static final String SVC = "chat-service";
    private static final String AF = "AF-20261106-425";

    @TempDir
    Path tmp;

    private AutoFixProperties props;
    private WorktreeManager manager;
    private Path repo;

    @BeforeEach
    void setUp() {
        props = new AutoFixProperties();
        manager = new WorktreeManager(props);
        repo = tmp.resolve("repo");
        try {
            // 先建目录再 init: ProcessRunner 对不存在的工作目录只返回 EXIT_LAUNCH_FAILED
            // 哨兵而不抛异常, git init 会静默没跑, 后面每个用例都会以一个难以理解的方式失败
            Files.createDirectories(repo.resolve("svc"));
            Files.writeString(repo.resolve("svc/A.java"), "class A {}\n");
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        // -b master: resolveBase 只认 origin/master 与 master, 而 git 的默认分支名
        // 受 init.defaultBranch 影响(可能是 main), 不指定就会让测试在别的机器上失败
        GitCommand.run(repo, 15, "init", "-q", "-b", "master");
        GitCommand.run(repo, 15, "config", "user.email", "t@t.local");
        GitCommand.run(repo, 15, "config", "user.name", "t");
        GitCommand.run(repo, 15, "add", "-A");
        GitCommand.run(repo, 15, "commit", "-q", "-m", "init");
        assertTrue(isValidWorktree(repo), "测试仓库本身没建起来, 后续用例全部无意义");
    }

    /** worktree 是否仍是一个合法可用的工作树(而不只是目录还在) */
    private static boolean isValidWorktree(Path wt) {
        return Files.isDirectory(wt) && GitCommand.run(wt, 15, "rev-parse", "--git-dir").ok();
    }

    // ==================== ① 唯一路径 ====================

    @Test
    void pathCarriesServiceAfNoAndRunId() {
        Path p = manager.newPath(SVC, AF, repo);
        String name = p.getFileName().toString();

        // afNo 进路径不只是为了唯一: 出事故时 ls 一眼就能认出这是哪个工单的目录,
        // 而不是面对一堆同名 chat-service 靠 mtime 猜
        assertTrue(name.startsWith(SVC + "-" + AF + "-"), "目录名要能看出 service 与工单: " + name);
        assertEquals(SVC.length() + 1 + AF.length() + 1 + 8, name.length(),
                "runId 固定 8 位 hex: " + name);
        assertEquals(manager.worktreeRoot(repo), p.getParent());
    }

    @Test
    void twoRunsOfSameTicketGetDifferentPaths() {
        // 回放同一工单是常态动作(本次排查就连跑了 8 次), 路径必须每次都新
        assertNotEquals(manager.newPath(SVC, AF, repo), manager.newPath(SVC, AF, repo));
    }

    @Test
    void concurrentEnsureOnSameServiceAllGetTheirOwnWorktree() throws Exception {
        // 直接复刻事故场景: 4 条链路同时对同一 service + 同一 afNo 建 worktree。
        // 旧实现下它们会拿到同一个路径, 后到的把先到的删掉。
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Path>> fs = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                fs.add(pool.submit(() -> {
                    start.await();      // 尽量让它们真的同时冲进 ensure
                    return manager.ensure(SVC, AF, repo);
                }));
            }
            start.countDown();

            Set<Path> paths = new HashSet<>();
            for (Future<Path> f : fs) {
                paths.add(f.get(120, TimeUnit.SECONDS));
            }
            assertEquals(threads, paths.size(), "四条并发链路必须各拿到自己的目录");
            for (Path p : paths) {
                assertTrue(isValidWorktree(p),
                        "并发结束后每个 worktree 都该还在且合法(没被别人删掉): " + p);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void ensureDoesNotRemoveThePreviousRunWorktree() throws Exception {
        // 事故的最小复现: 顺序两次 ensure 同一 service。
        // 旧实现第二次开头就 remove(service, repoPath), 第一次的目录直接没了。
        Path first = manager.ensure(SVC, AF, repo);
        Files.writeString(first.resolve("svc/A.java"), "class A { int patched = 1; }\n");

        Path second = manager.ensure(SVC, AF, repo);

        assertNotEquals(first, second);
        assertTrue(isValidWorktree(first), "第一次的 worktree 不该被第二次 ensure 删掉");
        // 而且里面的改动还在——审查/编译可能正在这个目录上跑
        assertTrue(Files.readString(first.resolve("svc/A.java")).contains("patched"),
                "第一次 worktree 里已应用的补丁不该被抹掉");
        assertTrue(isValidWorktree(second));
    }

    // ==================== ② remove 只认调用方自己的 Path ====================

    @Test
    void removeDeletesOnlyTheGivenPath() {
        Path mine = manager.ensure(SVC, AF, repo);
        Path others = manager.ensure(SVC, AF, repo);

        manager.remove(mine, repo);

        assertFalse(Files.exists(mine), "自己的 worktree 该被清掉");
        assertTrue(isValidWorktree(others), "别人的 worktree 一个字节都不该动");
    }

    @Test
    void removeIsIdempotentAndNullSafe() {
        Path wt = manager.ensure(SVC, AF, repo);

        manager.remove(wt, repo);
        // 收尾路径会在多个分支里被调, 重复调不该抛; 传 null 也不该抛
        manager.remove(wt, repo);
        manager.remove(null, repo);

        assertFalse(Files.exists(wt));
    }

    @Test
    void removeAlsoDropsGitMetadataSoNextAddDoesNotCollide() {
        // remove 失败时会 deleteRecursively + prune; 这里验的是正常路径下
        // git 的 worktree 元数据也确实清干净了(否则 git worktree list 会越积越长)
        Path wt = manager.ensure(SVC, AF, repo);
        manager.remove(wt, repo);

        GitCommand.Out list = GitCommand.run(repo, 15, "worktree", "list", "--porcelain");
        assertTrue(list.ok());
        assertFalse(list.stdout().contains(wt.getFileName().toString()),
                "已删的 worktree 不该还挂在 git worktree list 里: " + list.stdout());
    }

    // ==================== ③ 反查(full 模式人工重验用) ====================

    @Test
    void findExistingLocatesTheRetainedWorktree() {
        Path wt = manager.ensure(SVC, AF, repo);

        Optional<Path> found = manager.findExisting(SVC, AF, repo);

        assertTrue(found.isPresent(), "路径带随机 runId 拼不出来, 只能靠前缀反查");
        assertEquals(wt, found.get());
    }

    @Test
    void findExistingReturnsEmptyForUnknownTicket() {
        manager.ensure(SVC, AF, repo);

        assertTrue(manager.findExisting(SVC, "AF-99999999-001", repo).isEmpty());
        assertTrue(manager.findExisting("order-service", AF, repo).isEmpty());
        // 根目录压根不存在时也不能炸。注意得用一个**父目录也不存在**的路径:
        // 默认 root 是 {repo}/../.autofix-wt, 传 tmp 下另一个兄弟目录会算出同一个 root,
        // 于是反查到上面刚建的 worktree——那不是"不炸", 是断言假
        assertTrue(manager.findExisting(SVC, AF, tmp.resolve("gone/no-such-repo")).isEmpty());
    }

    @Test
    void findExistingDoesNotMatchTheMergeWorktree() {
        Path work = manager.ensure(SVC, AF, repo);
        // PatchFlow 在 full 模式下给 merge 分支另建一个 worktree, 名字是 {service}-merge-{afNo}-{runId}
        manager.ensure(SVC + "-merge", AF, repo);

        Optional<Path> found = manager.findExisting(SVC, AF, repo);

        assertTrue(found.isPresent());
        assertEquals(work, found.get(), "人工重验要的是 fix 分支那个, 不能捞到 merge 的");
    }

    // ==================== ④ 外部输入不能逃出 worktree 根 ====================

    @Test
    void malformedServiceOrAfNoCannotEscapeTheRoot() {
        Path root = manager.worktreeRoot(repo);

        for (String bad : new String[]{"../../etc", "/", "..", "", null, "a b/c"}) {
            Path p = manager.newPath(bad, bad, repo);
            // normalize 之后仍必须在 root 之下: service 来自日志 logstore 名、
            // afNo 来自台账, 都是外部输入, 一个畸形值不该有能力写到仓库外面去
            assertTrue(p.normalize().startsWith(root.normalize()),
                    "路径逃出了 worktree 根: " + bad + " -> " + p);
        }
    }

    @Test
    void worktreeRootHonorsConfig() {
        Path custom = tmp.resolve("elsewhere");
        props.getPatch().setWorktreeRoot(custom.toString());

        assertEquals(custom, manager.worktreeRoot(repo));
        assertEquals(custom, manager.newPath(SVC, AF, repo).getParent());
    }

    // ==================== ⑤ 失败归因 ====================

    @Test
    void ensureFailsLoudlyWhenRepoHasNoMasterRef() throws Exception {
        Path empty = tmp.resolve("empty-repo");
        Files.createDirectories(empty);
        GitCommand.run(empty, 15, "init", "-q", "-b", "trunk");

        // 无 master/origin/master 时必须硬失败: 悄悄退回某个随机 HEAD 当基线,
        // 会让"补丁基于哪个版本"这件事彻底失去答案
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> manager.ensure(SVC, AF, empty));
        assertTrue(ex.getMessage().contains("无法建立补丁基线"), ex.getMessage());
    }
}
