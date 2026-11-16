package com.weizy.autofix.patch;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.llm.LlmClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * corrupt patch 的格式重试。
 *
 * 重点测两件事: ① 只对 corrupt patch 重试(其余失败原因一律不碰 LLM);
 * ② 重试产物必须重过 generate 的全套校验——"修好了"由 git apply --check 说了算,
 * 不由 LLM 说"我修好了"说了算。后者是这条链路唯一的客观判据, 不能被省掉。
 */
class PatchFormatFixerTest {

    private static final Path REPO = Path.of("/tmp/autofix-repo");
    private static final String RAW = "--- a/A.java\n+++ b/A.java\n@@ -1,3 +1,3 @@\n x\n-y\n+z\n";
    private static final String CORRUPT = "git apply --check 预校验失败: error: corrupt patch at line 13"
            + " (补丁自身结构损坏, 与仓库基线无关: 多为 @@ 头声明的行数与块内实际行数不符)";
    private static final String BASELINE = "git apply --check 预校验失败: error: patch does not apply"
            + " (上下文不匹配=补丁基线与 origin/master 已分叉)";

    private LlmClient llm;
    private PatchGenerator generator;
    private AutoFixProperties props;
    private PatchFormatFixer fixer;

    @BeforeEach
    void setUp() {
        llm = mock(LlmClient.class);
        generator = mock(PatchGenerator.class);
        props = new AutoFixProperties();
        fixer = new PatchFormatFixer(llm, generator, props);
    }

    private static PatchGenerator.GeneratedPatch generated(String text) {
        return new PatchGenerator.GeneratedPatch(text, List.of("A.java"), 1);
    }

    // ---------- worthRetrying: 只有 corrupt 值得重试 ----------

    @Test
    void onlyCorruptPatchIsWorthRetrying() {
        assertTrue(PatchFormatFixer.worthRetrying(CORRUPT));
        assertFalse(PatchFormatFixer.worthRetrying(BASELINE),
                "基线分叉要的是重新生成, 修格式救不了");
        assertFalse(PatchFormatFixer.worthRetrying("LLM 未产出 patch 字段"),
                "模型根本没产出补丁, 再问一次只是再赌一次");
        assertFalse(PatchFormatFixer.worthRetrying("patch 文本不含 unified diff 标记"));
        assertFalse(PatchFormatFixer.worthRetrying("补丁解析不出任何目标文件"));
        assertFalse(PatchFormatFixer.worthRetrying(null));
    }

    @Test
    void skipsWithoutTouchingLlmWhenNotCorrupt() {
        assertEquals(Optional.empty(), fixer.tryFix(REPO, RAW, BASELINE));
        verifyNoInteractions(llm);
        assertNull(fixer.lastAttemptNote(), "没重试就不该留 note, 否则报告会谎称试过");
    }

    @Test
    void skipsWhenAttemptsDisabled() {
        // 回滚开关: 设 0 必须完全恢复"失败即 ABORTED"的原行为
        props.getPatch().setFormatFixAttempts(0);
        assertEquals(Optional.empty(), fixer.tryFix(REPO, RAW, CORRUPT));
        verifyNoInteractions(llm);
        verifyNoInteractions(generator);
    }

    // ---------- 修好了: 必须由 git apply --check 确认 ----------

    @Test
    void returnsFixedPatchOnlyAfterGeneratorRevalidates() {
        String fixed = RAW.replace("@@ -1,3 +1,3 @@", "@@ -1,2 +1,2 @@");
        when(llm.fixPatchFormat(RAW, CORRUPT)).thenReturn(Optional.of(fixed));
        when(generator.generate(REPO, fixed)).thenReturn(Optional.of(generated(fixed)));

        Optional<PatchGenerator.GeneratedPatch> r = fixer.tryFix(REPO, RAW, CORRUPT);

        assertTrue(r.isPresent());
        assertEquals(fixed, r.get().text());
        // 关键: 必须真的重跑了 generate, 而不是相信 LLM 说"我修好了"
        verify(generator).generate(REPO, fixed);
        assertNotNull(fixer.lastAttemptNote());
        assertTrue(fixer.lastAttemptNote().contains("成功"), "报告要能看出这次是救回来的");
        assertTrue(fixer.lastAttemptNote().contains("corrupt patch"), "note 里要留原始报错, 便于统计模型格式能力");
    }

    @Test
    void givesUpWhenLlmRefusesToFix() {
        when(llm.fixPatchFormat(anyString(), anyString())).thenReturn(Optional.empty());

        assertEquals(Optional.empty(), fixer.tryFix(REPO, RAW, CORRUPT));
        verify(generator, never()).generate(any(), anyString());
        assertTrue(fixer.lastAttemptNote().contains("放弃"), "LLM 放弃要说清是它放弃的, 不是我们没试");
    }

    // ---------- 修不好: 不无限重试 ----------

    @Test
    void stopsImmediatelyWhenNewErrorIsNotCorrupt() {
        // 修完格式变成"基线不匹配": 再修格式也没用, 必须立即停而不是耗满 attempts
        props.getPatch().setFormatFixAttempts(3);
        when(llm.fixPatchFormat(anyString(), anyString())).thenReturn(Optional.of(RAW));
        when(generator.generate(any(), anyString())).thenReturn(Optional.empty());
        when(generator.lastAbortReason()).thenReturn(BASELINE);

        assertEquals(Optional.empty(), fixer.tryFix(REPO, RAW, CORRUPT));
        verify(llm, times(1)).fixPatchFormat(anyString(), anyString());
    }

    @Test
    void respectsAttemptsCeilingWhenStillCorrupt() {
        props.getPatch().setFormatFixAttempts(2);
        when(llm.fixPatchFormat(anyString(), anyString())).thenReturn(Optional.of(RAW));
        when(generator.generate(any(), anyString())).thenReturn(Optional.empty());
        when(generator.lastAbortReason()).thenReturn(CORRUPT);

        assertEquals(Optional.empty(), fixer.tryFix(REPO, RAW, CORRUPT));
        verify(llm, times(2)).fixPatchFormat(anyString(), anyString());
        assertTrue(fixer.lastAttemptNote().contains("第 2 次"), "note 要反映最后一次尝试");
    }

    @Test
    void singleAttemptByDefault() {
        assertEquals(1, props.getPatch().getFormatFixAttempts(),
                "默认必须是 1: 格式订正是确定性任务, 一次不成就说明模型能力不足, 多轮只是烧 token");
        when(llm.fixPatchFormat(anyString(), anyString())).thenReturn(Optional.of(RAW));
        when(generator.generate(any(), anyString())).thenReturn(Optional.empty());
        when(generator.lastAbortReason()).thenReturn(CORRUPT);

        fixer.tryFix(REPO, RAW, CORRUPT);
        verify(llm, times(1)).fixPatchFormat(anyString(), anyString());
    }

    @Test
    void noteIsResetBetweenCalls() {
        when(llm.fixPatchFormat(anyString(), anyString())).thenReturn(Optional.empty());
        fixer.tryFix(REPO, RAW, CORRUPT);
        assertNotNull(fixer.lastAttemptNote());

        // 第二次是"不该重试"的原因: note 必须清掉, 否则报告会带上上一次的残留说明
        fixer.tryFix(REPO, RAW, BASELINE);
        assertNull(fixer.lastAttemptNote(), "lastAttemptNote 是共享字段, 每次调用开头必须重置");
    }
}
