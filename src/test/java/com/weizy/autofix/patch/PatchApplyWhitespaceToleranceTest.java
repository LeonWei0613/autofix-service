package com.weizy.autofix.patch;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.gitops.GitCommand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * git apply 的空白容错(--ignore-whitespace)测试, 走真实仓库(@TempDir git init)。
 *
 * 钉的是 2026-11-06 AF-20261106-425 回放**走得最远的那一次**: 补丁的目标文件路径正确、
 * 修复逻辑正确(token 空校验 + 单独 catch IllegalArgumentException), 字节级比对还证明了
 * 喂给 LLM 的代码切片 25 行与真实文件 0 处不一致——唯一的问题是 LLM 把最后两行上下文的
 * 缩进各少写了 1 个空格(7 vs 8、3 vs 4), git apply 就把整条补丁拒了。
 * 38 份历史回放快照里"上下文不匹配"占 4 份(≈10%)。
 *
 * 放宽门禁必须同时钉住它的**边界**, 否则"容错"会悄悄变成"什么都放行":
 * ① 只放宽上下文行的**匹配**, 不改写补丁内容——'+' 行仍逐字插入;
 * ② 落盘时上下文行取的是**原文件的字节**(已实证), 所以既有缩进不会被补丁里的错误缩进带偏;
 * ③ 真实的**内容**漂移仍然必须被拒, 容错不是万能钥匙;
 * ④ 预校验(PatchGenerator)与实际应用(PatchApplier)的口径必须一致, 靠共用 applyArgs 保证。
 */
class PatchApplyWhitespaceToleranceTest {

    /** 多模块布局: 路径首段是模块目录, 顺带覆盖"缺前缀就 does not exist"的那类补丁形状 */
    private static final String SRC = "svc/src/main/java/com/x/Pusher.java";

    @TempDir
    Path tmp;

    private AutoFixProperties props;
    private PatchGenerator generator;
    private PatchApplier applier;
    private Path repo;

    private static String sp(int n) {
        return " ".repeat(n);
    }

    /** 原文件: 第 4~7 行缩进分别是 4/8/8/4, 最后两行的 '}' 就是 AF-425 里被写错的那两行 */
    private static String fixtureSource() {
        return "package com.x;\n"
                + "\n"
                + "public class Pusher {\n"
                + sp(4) + "public void push(String token) {\n"
                + sp(8) + "doPush(token);\n"
                + sp(8) + "}\n"
                + sp(4) + "}\n"
                + "}\n";
    }

    /**
     * 复刻 AF-425: 末尾两行上下文各少 1 个空格(补丁写 7/3, 文件是 8/4)。
     * 刻意用字符串拼接而不是 text block——text block 会按最小缩进整体 dedent,
     * 而本测试的全部意义就在于**空格数是几**, 任何自动缩进处理都会把证据抹掉。
     */
    private static String patchWithDriftedIndent(String methodLine) {
        return "--- a/" + SRC + "\n"
                + "+++ b/" + SRC + "\n"
                + "@@ -4,4 +4,7 @@\n"
                + " " + methodLine + "\n"
                + "-" + sp(8) + "doPush(token);\n"
                + "+" + sp(8) + "if (token == null || token.isEmpty()) {\n"
                + "+" + sp(12) + "throw new IllegalArgumentException(\"token 不能为空\");\n"
                + "+" + sp(8) + "}\n"
                + "+" + sp(8) + "doPush(token);\n"
                + " " + sp(7) + "}\n"
                + " " + sp(3) + "}\n";
    }

    private static String driftedPatch() {
        return patchWithDriftedIndent(sp(4) + "public void push(String token) {");
    }

    @BeforeEach
    void setUp() throws Exception {
        props = new AutoFixProperties();
        generator = new PatchGenerator(props);
        applier = new PatchApplier(props);
        repo = tmp.resolve("repo");
        Files.createDirectories(repo.resolve("svc/src/main/java/com/x"));
        GitCommand.run(repo, 15, "init", "-q");
        GitCommand.run(repo, 15, "config", "user.email", "t@t.local");
        GitCommand.run(repo, 15, "config", "user.name", "t");
        Files.writeString(repo.resolve(SRC), fixtureSource());
        GitCommand.run(repo, 15, "add", "-A");
        GitCommand.run(repo, 15, "commit", "-q", "-m", "init");
    }

    // ==================== ① 空白漂移被救回 / 关掉开关就恢复严格 ====================

    @Test
    void whitespaceOnlyContextDriftIsToleratedByDefault() {
        assertTrue(props.getPatch().isApplyIgnoreWhitespace(), "默认就该开启容错, 否则这一档仍 100% ABORTED");

        Optional<PatchGenerator.GeneratedPatch> p = generator.generate(repo, driftedPatch());

        assertTrue(p.isPresent(), () -> "仅缩进漂移不该被拒: " + generator.lastAbortReason());
        assertEquals(List.of(SRC), p.get().files());
        assertEquals(4, p.get().plusLines());
    }

    @Test
    void strictModeRejectsTheSamePatch() {
        // kill switch 必须真的有效: 设 false 即回到 2026-11-06 之前的严格语义, 且无需改代码
        props.getPatch().setApplyIgnoreWhitespace(false);

        assertTrue(generator.generate(repo, driftedPatch()).isEmpty());
        assertTrue(generator.lastAbortReason().contains("已分叉"),
                "严格模式的原因仍应指向基线分叉(此时空白差异确实是候选之一): " + generator.lastAbortReason());
    }

    // ==================== ② 容错不是万能钥匙: 内容漂移仍必须被拒 ====================

    @Test
    void contentDriftIsStillRejectedEvenWithTolerance() {
        // 上下文行的**文字**对不上(不是空格数对不上): 忽略空白也救不了, 必须仍然 ABORTED。
        // 少了这条, "容错"就可能被写成"什么都放行", 那比原来的严格匹配危险得多
        String contentDrift = patchWithDriftedIndent(sp(4) + "public void pushSomethingElse(String token) {");

        assertTrue(generator.generate(repo, contentDrift).isEmpty());
        String reason = generator.lastAbortReason();
        assertTrue(reason.contains("非缩进问题"),
                "已忽略空白仍失败时不得再让人去查缩进(那是已排除的候选): " + reason);
    }

    // ==================== ③ 落盘语义: 既有缩进不被带偏, '+' 行逐字插入 ====================

    @Test
    void toleranceKeepsOriginalIndentationAndInsertsPlusLinesVerbatim() throws Exception {
        assertNull(applier.apply(repo, driftedPatch()), "预校验能过的补丁, 应用不该失败");

        List<String> lines = Files.readAllLines(repo.resolve(SRC));
        // 期望: 原第 5 行被 4 个 '+' 行替换, 其余原样。前导空格数逐行钉死
        List<Integer> indents = lines.stream()
                .map(l -> l.length() - l.stripLeading().length())
                .toList();
        assertEquals(List.of(0, 0, 0, 4, 8, 12, 8, 8, 8, 4, 0), indents,
                "落盘结果与预期不符, 逐行= " + lines);

        // 关键安全性质: 补丁把这两行的上下文写成 7/3 空格, 但落盘后仍是原文件的 8/4——
        // git 的上下文行取自**原文件字节**, 所以容错不会把 LLM 写错的缩进扩散进代码库
        assertEquals(sp(8) + "}", lines.get(8), "第 9 行应保持原文件的 8 空格, 不得被补丁的 7 空格带偏");
        assertEquals(sp(4) + "}", lines.get(9), "第 10 行应保持原文件的 4 空格, 不得被补丁的 3 空格带偏");
        // '+' 行则是逐字插入(容错只放宽匹配, 不改写内容)
        assertEquals(sp(12) + "throw new IllegalArgumentException(\"token 不能为空\");", lines.get(5));
    }

    @Test
    void applierAcceptsWhatPrecheckAccepted() {
        // 端到端的口径一致: 预校验放行 -> 应用必须也成功。两边若各拼一份参数,
        // 这里就会失败(白建一次 worktree、白跑一次分级), 所以它是 applyArgs 共用的行为级证据
        Optional<PatchGenerator.GeneratedPatch> p = generator.generate(repo, driftedPatch());
        assertTrue(p.isPresent(), () -> "预校验应放行: " + generator.lastAbortReason());

        assertNull(applier.apply(repo, p.get().text()), "预校验放行但应用失败 = 两边容错口径漂移");
    }

    // ==================== ④ 参数拼装: 两个调用点不可能漂 ====================

    @Test
    void checkAndApplyArgsDifferOnlyByCheckFlag() {
        // 结构性保证: 预校验与真应用的参数除了 --check 必须完全相同。
        // 只测 applyArgs 的返回值不够——这条断言的是"两边容错一致"这个不变量本身
        for (boolean ws : new boolean[]{true, false}) {
            List<String> check = Arrays.asList(PatchGenerator.applyArgs(true, ws));
            List<String> apply = Arrays.asList(PatchGenerator.applyArgs(false, ws));
            List<String> checkMinusFlag = check.stream().filter(a -> !a.equals("--check")).toList();
            assertEquals(apply, checkMinusFlag, "ws=" + ws + " 时两边参数不一致: " + check + " vs " + apply);
        }
    }

    @Test
    void applyArgsCarriesFlagOnlyWhenEnabled() {
        assertEquals(List.of("apply", "--ignore-whitespace", "--check", "-"),
                Arrays.asList(PatchGenerator.applyArgs(true, true)));
        assertEquals(List.of("apply", "--ignore-whitespace", "-"),
                Arrays.asList(PatchGenerator.applyArgs(false, true)));
        // 关掉时不得残留标志, 否则 kill switch 是假的
        assertEquals(List.of("apply", "--check", "-"),
                Arrays.asList(PatchGenerator.applyArgs(true, false)));
        assertEquals(List.of("apply", "-"),
                Arrays.asList(PatchGenerator.applyArgs(false, false)));
    }

    // ==================== ⑤ 归因提示: 三类失败必须分开说 ====================

    /**
     * @@ 头声明新侧 7 行、块内实际 5 行(1 上下文 + 2 '+' + 2 上下文) -> git 报 corrupt patch。
     * 这是 2026-11-06 AF-20261106-425 第 5 次回放的实际失败形状(它那份声明 7、实际 6)。
     *
     * 当时报告的 note 写的是"已忽略上下文空白差异仍不匹配: 补丁内容与基线真的对不上"——
     * 而 corrupt patch 是补丁**自身结构**损坏, 与仓库基线毫无关系。把人引去查基线, 与编译门
     * "环境故障被归因成 LLM 拒绝修订"是同一个病, 也是本次要消灭的那一类。
     */
    @Test
    void corruptPatchIsNotBlamedOnTheBaseline() {
        String misCounted = "--- a/" + SRC + "\n+++ b/" + SRC + "\n@@ -4,4 +4,7 @@\n"
                + " " + sp(4) + "public void push(String token) {\n"
                + "-" + sp(8) + "doPush(token);\n"
                + "+" + sp(8) + "check(token);\n"
                + "+" + sp(8) + "doPush(token);\n"
                + " " + sp(8) + "}\n"
                + " " + sp(4) + "}\n";

        assertTrue(generator.generate(repo, misCounted).isEmpty());
        String reason = generator.lastAbortReason();
        assertTrue(reason.contains("corrupt patch"), "应原样带上 git 的报错供定位: " + reason);
        assertTrue(reason.contains("结构损坏"), "corrupt patch 必须归因到补丁自身而不是基线: " + reason);
        assertTrue(reason.contains("行数"), "未给出可操作的下一步(去数 @@ 声明与块内行数): " + reason);
        assertFalse(reason.contains("基线真的对不上"), "仍在把结构性损坏说成基线不匹配: " + reason);
        assertFalse(reason.contains("非缩进问题"), "结构损坏与缩进无关, 不得沿用容错档的措辞: " + reason);
    }

    @Test
    void hintSeparatesTheThreeFailureClasses() {
        // 纯函数级: 三类输出各归各类, 不互相串味。corrupt patch 优先于容错开关判断——
        // 它与开关无关, 两种模式下都得说结构损坏
        assertTrue(PatchGenerator.applyHint("error: corrupt patch at line 30", true).contains("结构损坏"));
        assertTrue(PatchGenerator.applyHint("error: corrupt patch at line 30", false).contains("结构损坏"),
                "corrupt patch 的归因不该随容错开关变");

        String tolerant = PatchGenerator.applyHint("error: patch does not apply", true);
        assertTrue(tolerant.contains("非缩进问题"), "已开容错就不该再让人去查缩进");
        assertTrue(tolerant.contains("块尾缺上下文"), "漏了已取证的第二个候选(AF-425 的真凶)");

        assertTrue(PatchGenerator.applyHint("error: patch does not apply", false).contains("已分叉"),
                "未开容错时空白差异仍在候选里, 该按基线分叉说");
        assertTrue(PatchGenerator.applyHint(null, true).contains("非缩进问题"), "git 无输出时不得抛异常");
    }
}
