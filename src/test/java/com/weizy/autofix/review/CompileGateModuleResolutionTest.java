package com.weizy.autofix.review;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * mvn 执行目标定位测试(CompileGate.resolveMavenTarget, UnitTestGate 共用同一套)。
 *
 * 钉的是 2026-11-06 的真实事故: 原先固定在 worktree 根跑 mvn, 而多模块仓库
 * (chat_service/order_service/data-service)根目录没有 pom.xml, 必然得到
 * "there is no POM in this directory"。该缺陷长期未暴露, 是因为当时
 * patch.include-services 的成员恰好全是单模块的 cloud 系仓库——接入 chat-service
 * 后第一次回放(AF-20261106-425)就 100% 命中。
 *
 * 两条必须同时成立的性质:
 * ① cloud 系(根有 pom)行为零回归——它占台账绝大多数样本, 不能为了修多模块而弄坏它;
 * ② 定位不出唯一模块时**判据失效(infra)而不是随便挑一个**——挑错模块会得到
 *   "编译通过"的假绿, 那比失败危险得多(失败会转人工, 假绿会一路走到提 MR)。
 */
class CompileGateModuleResolutionTest {

    @TempDir
    Path worktree;

    /** 造一个带 pom.xml 的目录(内容无所谓, 定位只看文件在不在) */
    private void pom(Path dir) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("pom.xml"), "<project/>\n");
    }

    /** 造最小合法 unified diff(parseFiles 靠 +++ b/ 行取目标文件) */
    private static String diff(String... files) {
        StringBuilder sb = new StringBuilder();
        for (String f : files) {
            sb.append("--- a/").append(f).append('\n')
                    .append("+++ b/").append(f).append('\n')
                    .append("@@ -1 +1 @@\n-x\n+y\n");
        }
        return sb.toString();
    }

    private static final String CHAT_SRC =
            "chat-service/src/main/java/com/xiaoluyy/chat/push/oppo/SendNotificationOPPO.java";
    private static final String THRIFT_SRC =
            "chat-thrift/src/main/java/com/xiaoluyy/chat/thrift/ChatService.java";

    // ==================== ① 单模块仓库: 与历史行为完全一致 ====================

    @Test
    void singleModuleRepoUsesRootPomEvenWhenPatchIsInSubdir() throws IOException {
        // cloud 系布局: 根有 pom, 源码在 src/main/java 下。必须仍用根 pom——
        // 否则占台账绝大多数的 cloud 系样本会全部回归失败
        pom(worktree);
        pom(worktree.resolve("src"));   // 干扰项: 子目录也有 pom 也不该被选中

        CompileGate.MavenTarget t = CompileGate.resolveMavenTarget(worktree, diff("src/main/java/Foo.java"));

        assertTrue(t.resolved());
        assertEquals(worktree.resolve("pom.xml"), t.pom().get());
    }

    @Test
    void singleModuleRepoResolvesWithoutLookingAtPatch() throws IOException {
        // 根有 pom 时不依赖补丁内容: 补丁解析不出文件也能编译(根 pom 就是唯一答案)
        pom(worktree);

        CompileGate.MavenTarget t = CompileGate.resolveMavenTarget(worktree, "这不是 diff");

        assertTrue(t.resolved());
        assertEquals(worktree.resolve("pom.xml"), t.pom().get());
    }

    // ==================== ② 多模块仓库: 取补丁文件路径首段 ====================

    @Test
    void multiModuleRepoResolvesToPatchedModule() throws IOException {
        // chat_service 真实布局: 根无 pom, 三个子模块各带 pom
        pom(worktree.resolve("chat-service"));
        pom(worktree.resolve("chat-thrift"));
        pom(worktree.resolve("chat-dubbo-api"));

        CompileGate.MavenTarget t = CompileGate.resolveMavenTarget(worktree, diff(CHAT_SRC));

        assertTrue(t.resolved());
        assertEquals(worktree.resolve("chat-service/pom.xml"), t.pom().get());
    }

    @Test
    void multiModuleRepoPicksSiblingModuleWhenPatchIsThere() throws IOException {
        // 同一个仓库换个模块出事, 就得跑另一个 pom: 证明取的是补丁路径而不是硬编码模块名
        pom(worktree.resolve("chat-service"));
        pom(worktree.resolve("chat-thrift"));

        CompileGate.MavenTarget t = CompileGate.resolveMavenTarget(worktree, diff(THRIFT_SRC));

        assertTrue(t.resolved());
        assertEquals(worktree.resolve("chat-thrift/pom.xml"), t.pom().get());
    }

    @Test
    void severalFilesInSameModuleStillResolveToThatModule() throws IOException {
        // 补丁改同模块多个文件很常见(实现类 + 调用方), 不能因此判成"跨模块"
        pom(worktree.resolve("chat-service"));

        CompileGate.MavenTarget t = CompileGate.resolveMavenTarget(worktree, diff(
                CHAT_SRC,
                "chat-service/src/main/java/com/xiaoluyy/chat/push/pusher/AndroidPusherImpl.java"));

        assertTrue(t.resolved());
        assertEquals(worktree.resolve("chat-service/pom.xml"), t.pom().get());
    }

    // ==================== ③ 定位不出唯一模块: 判据失效, 绝不猜 ====================

    @Test
    void crossModulePatchIsUnresolvedWithActionableReason() throws IOException {
        // 没有聚合 pom 就编不了两个模块。这里必须失效而不是挑一个:
        // 只编 chat-service 会漏掉 chat-thrift 的破坏, 得到假绿
        pom(worktree.resolve("chat-service"));
        pom(worktree.resolve("chat-thrift"));

        CompileGate.MavenTarget t = CompileGate.resolveMavenTarget(worktree, diff(CHAT_SRC, THRIFT_SRC));

        assertFalse(t.resolved());
        assertTrue(t.issue().contains("跨 2 个模块"), "实际: " + t.issue());
        assertTrue(t.issue().contains("chat-service") && t.issue().contains("chat-thrift"),
                "必须列出是哪两个模块, 否则人工还得自己翻补丁: " + t.issue());
    }

    @Test
    void moduleDirectoryWithoutPomIsUnresolved() throws IOException {
        // 首段推导出的目录不存在 pom(仓库布局与假设不符): 说清是哪个目录, 别让人猜
        Files.createDirectories(worktree.resolve("chat-service/src"));

        CompileGate.MavenTarget t = CompileGate.resolveMavenTarget(worktree, diff(CHAT_SRC));

        assertFalse(t.resolved());
        assertTrue(t.issue().contains("chat-service"), "实际: " + t.issue());
        assertTrue(t.issue().contains("pom.xml"));
    }

    @Test
    void pomDirectoryIsNotTreatedAsPomFile() throws IOException {
        // 边界: chat-service/pom.xml 是个**目录**而不是文件时不得当成定位成功
        // (Files.isRegularFile 而不是 exists, 否则这里会放行并在 mvn 上炸出难懂的错)
        Files.createDirectories(worktree.resolve("chat-service/pom.xml"));

        CompileGate.MavenTarget t = CompileGate.resolveMavenTarget(worktree, diff(CHAT_SRC));

        assertFalse(t.resolved());
    }

    @Test
    void rootLevelPatchFileWithoutRootPomIsUnresolved() throws IOException {
        // 补丁文件在仓库根级(无 '/'): 推导不出模块目录
        pom(worktree.resolve("chat-service"));

        CompileGate.MavenTarget t = CompileGate.resolveMavenTarget(worktree, diff("README.md"));

        assertFalse(t.resolved());
        assertTrue(t.issue().contains("README.md"), "实际: " + t.issue());
    }

    @Test
    void patchWithoutTargetFilesIsUnresolved() throws IOException {
        // 解析不出 +++ b/ 行(LLM 输出了非 diff 文本却漏过了上游校验): 无文件可推导
        pom(worktree.resolve("chat-service"));

        CompileGate.MavenTarget t = CompileGate.resolveMavenTarget(worktree, "看起来是代码不是 diff");

        assertFalse(t.resolved());
        assertTrue(t.issue().contains("解析不出目标文件"), "实际: " + t.issue());
    }

    @Test
    void diffTrailingTimestampDoesNotBreakModuleInference() throws IOException {
        // 真实 git diff 的路径后跟 TAB + 时间戳; 首段推导必须在 parseFiles 截断之后才准确
        pom(worktree.resolve("chat-service"));

        CompileGate.MavenTarget t = CompileGate.resolveMavenTarget(worktree,
                "--- a/" + CHAT_SRC + "\n+++ b/" + CHAT_SRC + "\t2026-11-06 14:22:30\n@@ -1 +1 @@\n-x\n+y\n");

        assertTrue(t.resolved());
        assertEquals(worktree.resolve("chat-service/pom.xml"), t.pom().get());
    }

    // ==================== infra 结果的语义边界 ====================

    @Test
    void infraResultIsNeitherPassedNorRedline() {
        // 三态互斥: infra 不是"通过"(不能放行), 也不是"红线"(不是安全问题, 不该找安全负责人)
        GateResult r = GateResult.infra("no POM");

        assertFalse(r.passed());
        assertFalse(r.redline());
        assertTrue(r.infra());
        assertTrue(r.hasFindings());
        assertEquals("no POM", r.findings().get(0));
    }

    @Test
    void otherFactoriesNeverProduceInfra() {
        // 反向钉死: 只有 infra() 这一个入口能造出判据失效, 免得别处误用把真失败说成环境问题
        assertFalse(GateResult.pass().infra());
        assertFalse(GateResult.passWithNote("无对应测试类").infra());
        assertFalse(GateResult.failOne("编译错误").infra());
        assertFalse(GateResult.fail(java.util.List.of("编译错误")).infra());
        assertFalse(GateResult.redline("危险模式").infra());
    }
}
