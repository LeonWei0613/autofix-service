package com.weizy.autofix.patch;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.gitops.GitCommand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 补丁生成与预校验测试。git apply --check 走真实仓库(@TempDir git init):
 * 这一步是"补丁在真实代码树上能否干净应用"的唯一证据, 用 mock 测等于没测。
 * ABORTED 语义(失败不重试, 防 LLM 硬凑)同样必须有兜底。
 */
class PatchGeneratorTest {

    @TempDir
    Path tmp;

    private PatchGenerator generator;
    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        generator = new PatchGenerator(new AutoFixProperties());
        repo = tmp.resolve("repo");
        Files.createDirectories(repo);
        GitCommand.run(repo, 15, "init", "-q");
        GitCommand.run(repo, 15, "config", "user.email", "t@t.local");
        GitCommand.run(repo, 15, "config", "user.name", "t");
        Files.writeString(repo.resolve("Foo.java"), "line1\nline2\n");
        GitCommand.run(repo, 15, "add", "-A");
        GitCommand.run(repo, 15, "commit", "-q", "-m", "init");
    }

    private static String validDiff() {
        return """
                --- a/Foo.java
                +++ b/Foo.java
                @@ -1,2 +1,2 @@
                 line1
                -line2
                +line2-fixed
                """;
    }

    @Test
    void generateOkOnApplyablePatch() {
        Optional<PatchGenerator.GeneratedPatch> p = generator.generate(repo, validDiff());
        assertTrue(p.isPresent(), () -> "generate 应成功: " + generator.lastAbortReason());
        assertEquals(List.of("Foo.java"), p.get().files());
        assertEquals(1, p.get().plusLines());
        assertEquals("1 文件, +1 行", p.get().radius());
    }

    @Test
    void generateStripsCodeFence() {
        String fenced = "```diff\n" + validDiff() + "\n```\n";
        Optional<PatchGenerator.GeneratedPatch> p = generator.generate(repo, fenced);
        assertTrue(p.isPresent(), () -> "generate 应成功: " + generator.lastAbortReason());
        // 剥围栏后尾换行必须保留(git apply 的 corrupt patch 实测坑)
        assertEquals(validDiff(), p.get().text());
    }

    @Test
    void generateAbortsOnBlankPatch() {
        assertTrue(generator.generate(repo, "   ").isEmpty());
        assertTrue(generator.lastAbortReason().contains("未产出"));
    }

    @Test
    void generateAbortsOnCodeSnippet() {
        // 看起来是代码而不是补丁: 必须终止, 不能"猜"出补丁
        assertTrue(generator.generate(repo, "public void foo() { int x = 1; }").isEmpty());
        assertTrue(generator.lastAbortReason().contains("不含 unified diff"));
    }

    @Test
    void generateAbortsWhenContextMismatch() {
        // hunk 上下文与仓库内容对不上: apply --check 预演失败的 ABORTED 主场景
        String mismatched = """
                --- a/Foo.java
                +++ b/Foo.java
                @@ -1,2 +1,2 @@
                 line9
                -line2
                +x
                """;
        assertTrue(generator.generate(repo, mismatched).isEmpty());
        assertTrue(generator.lastAbortReason().contains("apply --check"));
    }

    @Test
    void stripCodeFenceKeepsInnerFences() {
        String raw = "```diff\n+++ b/Foo.java\n+```\nboxed\n+```\n```";
        String out = PatchGenerator.stripCodeFence(raw);
        assertTrue(out.startsWith("+++"));
        assertTrue(out.contains("boxed"));
    }

    @Test
    void looksLikeDiffTellsCodeFromDiff() {
        assertTrue(PatchGenerator.looksLikeDiff(validDiff()));
        assertTrue(PatchGenerator.looksLikeDiff("diff --git a/F b/F\n"));
        assertFalse(PatchGenerator.looksLikeDiff("just some code"));
    }

    @Test
    void parseFilesTrimsTimestampSuffix() {
        assertEquals(List.of("Foo.java"),
                PatchGenerator.parseFiles("+++ b/Foo.java\t2026-10-29 10:00:00.000000000 +0800\n"));
        assertEquals(List.of("A.java", "B.java"),
                PatchGenerator.parseFiles("--- a/A.java\n+++ b/A.java\n--- a/B.java\n+++ b/B.java\n"));
    }

    @Test
    void countPlusLinesIgnoresDiffHeader() {
        assertEquals(1, PatchGenerator.countPlusLines(validDiff()));
        // +++ 头行不是内容行
        assertEquals(0, PatchGenerator.countPlusLines("+++ b/X.java\n--- a/X.java\n"));
    }
}
