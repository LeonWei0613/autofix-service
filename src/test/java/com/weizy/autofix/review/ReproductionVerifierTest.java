package com.weizy.autofix.review;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.gitops.GitCommand;
import com.weizy.autofix.llm.LlmClient;
import com.weizy.autofix.llm.LlmDiagnosis;
import com.weizy.autofix.patch.PatchApplier;
import com.weizy.autofix.patch.WorktreeContext;
import com.weizy.autofix.review.ReproductionVerifier.ReproductionResult;
import com.weizy.autofix.review.ReproductionVerifier.TestCoords;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 复现先行门: 坐标推导(纯函数) + 早期降级路径 + 红检核心机制(精确 checkout 撤修复保留未跟踪测试)。
 * 红绿判定由 mvn 实际执行(命令结构与 UnitTestGate 同构), 这里钉的是不依赖 mvn 的可判定部分。
 */
class ReproductionVerifierTest {

    @TempDir
    Path tmp;

    private final AutoFixProperties props = new AutoFixProperties();
    private final LlmClient llm = mock(LlmClient.class);
    private final PatchApplier applier = mock(PatchApplier.class);
    private final ReproductionVerifier verifier = new ReproductionVerifier(props, llm, applier);

    // ==================== 坐标推导(纯函数) ====================

    @Test
    void deriveCoordsSingleModule() {
        TestCoords c = ReproductionVerifier.deriveTestCoords("src/main/java/com/x/Foo.java");
        assertEquals("src/test/java/com/x/FooReproTest.java", c.testFile());
        assertEquals("FooReproTest", c.testClass());
        assertEquals("com.x", c.packageName());
    }

    @Test
    void deriveCoordsMultiModule() {
        TestCoords c = ReproductionVerifier.deriveTestCoords("chat-service/src/main/java/com/x/y/Bar.java");
        assertEquals("chat-service/src/test/java/com/x/y/BarReproTest.java", c.testFile());
        assertEquals("BarReproTest", c.testClass());
        assertEquals("com.x.y", c.packageName());
    }

    @Test
    void deriveCoordsDefaultPackage() {
        TestCoords c = ReproductionVerifier.deriveTestCoords("src/main/java/Foo.java");
        assertEquals("src/test/java/FooReproTest.java", c.testFile());
        assertEquals("", c.packageName());
    }

    @Test
    void deriveCoordsNonStandardLayoutReturnsNull() {
        assertNull(ReproductionVerifier.deriveTestCoords("Foo.java"));
        assertNull(ReproductionVerifier.deriveTestCoords("src/com/x/Foo.java"));
        assertNull(ReproductionVerifier.deriveTestCoords("src/main/java/com/x/Foo.txt"));
    }

    // ==================== 早期降级路径(不依赖 mvn) ====================

    @Test
    void noJavaFileFails() {
        String patch = "--- a/db/001.sql\n+++ b/db/001.sql\n@@ -1 +1 @@\n-x\n+y\n";
        ReproductionResult r = verifier.verify(ctx(patch, tmp));
        assertFalse(r.verified());
        assertFalse(r.infraFailed());
        assertTrue(r.detail().contains("Java"));
    }

    @Test
    void nonStandardLayoutFails() {
        String patch = "--- a/Foo.java\n+++ b/Foo.java\n@@ -1 +1 @@\n-x\n+y\n";
        ReproductionResult r = verifier.verify(ctx(patch, tmp));
        assertFalse(r.verified());
        assertTrue(r.detail().contains("src/main/java"));
    }

    @Test
    void llmNoTestFails() throws Exception {
        Path wt = Files.createDirectories(tmp.resolve("wt"));
        Files.writeString(wt.resolve("pom.xml"), "<project/>");
        Path src = Files.createDirectories(wt.resolve("src/main/java/com/x"));
        Files.writeString(src.resolve("Foo.java"), "package com.x; public class Foo {}");
        when(llm.generateReproTest(any(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.empty());
        String patch = "--- a/src/main/java/com/x/Foo.java\n+++ b/src/main/java/com/x/Foo.java\n@@ -1 +1 @@\n-x\n+y\n";
        ReproductionResult r = verifier.verify(ctx(patch, wt));
        assertFalse(r.verified());
        assertFalse(r.infraFailed());
        assertTrue(r.detail().contains("LLM"));
    }

    // ==================== 红检核心机制: 精确 checkout 撤修复, 保留未跟踪复现测试 ====================

    @Test
    void checkoutRevertsFixButKeepsUntrackedReproTest() throws Exception {
        Path repo = Files.createDirectories(tmp.resolve("repo"));
        GitCommand.run(repo, 30, "init", "-q");
        GitCommand.run(repo, 30, "config", "user.email", "t@t.local");
        GitCommand.run(repo, 30, "config", "user.name", "t");
        Path foo = repo.resolve("Foo.java");
        Files.writeString(foo, "buggy");
        GitCommand.run(repo, 30, "add", ".");
        GitCommand.run(repo, 30, "commit", "-q", "-m", "init");

        // 模拟已应用的修复(已跟踪文件改动) + 新写入的复现测试(未跟踪)
        Files.writeString(foo, "fixed");
        Path repro = repo.resolve("FooReproTest.java");
        Files.writeString(repro, "test");

        GitCommand.Out co = GitCommand.run(repo, 30, "checkout", "HEAD", "--", "Foo.java");
        assertTrue(co.ok(), "checkout 应成功: " + co.tail());
        assertEquals("buggy", Files.readString(foo), "修复应被撤销回 HEAD");
        assertTrue(Files.exists(repro), "未跟踪的复现测试必须保留(红检靠它)");
        assertEquals("test", Files.readString(repro));
    }

    private WorktreeContext ctx(String patch, Path worktree) {
        LlmDiagnosis d = new LlmDiagnosis();
        d.setRootCause("rc");
        d.setConfidence("high");
        return new WorktreeContext("AF-T", "svc", tmp, worktree, patch, d, true);
    }
}