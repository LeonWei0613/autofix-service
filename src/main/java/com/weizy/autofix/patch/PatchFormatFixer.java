package com.weizy.autofix.patch;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.llm.LlmClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.Optional;

/**
 * corrupt patch 的格式重试(2026-11-16 加)。
 *
 * 起因: PatchFlow ② 原本"生成与预校验失败即 ABORTED, 不重试——防 LLM 硬凑"。
 * 这个顾虑对**内容**修订成立, 但对 corrupt patch 不成立: 它是补丁**自身结构**损坏
 * (裸空行缺行首空格 / 缺 ' '-'+' 标记 / @@ 计数与实际不符), 与修复内容的对错无关。
 * 2026-11-16 实测 AF-20261109-335: 诊断已确证真因(入口未校验 orderId 为空串)、
 * 置信度 high、修复位置正确, 却因为 line 13 是一个没有行首空格的空行而整条作废。
 * 一次格式错就丢掉一个本来正确的修复, 这个损失比"防硬凑"要防的风险大。
 *
 * "防硬凑"的顾虑由三道既有机制承担, 不靠"不重试":
 * ① 重试产物必须重过 PatchGenerator 全套校验(git apply --check) —— 与 ReviewPipeline
 *    "修订不豁免任何门禁"同一原则;
 * ② 修好格式后仍要过 ④ 四 gate, 内容对错在那里把关;
 * ③ prompt 是独立的"格式订正器"人设(ReviewPromptBuilder.FORMAT_FIX_SYSTEM_PROMPT),
 *    明令只修格式不改语义、无法只改格式就放弃 —— 不复用审查/修订人设,
 *    因为那些人设会诱导模型顺手"改进"内容, 而内容改动会绕过针对原补丁的审查结论。
 *
 * 只对 corrupt patch 重试, 且默认只试 1 次: 格式订正是确定性任务, 一次不成
 * 说明模型能力不足, 多轮只是烧 token(本工程被"修订轮 4 轮烧 1173s 仍失败"咬过)。
 */
@Slf4j
@Component
public class PatchFormatFixer {

    private final LlmClient llm;
    private final PatchGenerator generator;
    private final AutoFixProperties props;

    /** 最近一次重试的说明(报告用); null = 本次没有重试。单机单流水线, 不搞 ThreadLocal */
    private volatile String lastAttemptNote;

    public PatchFormatFixer(LlmClient llm, PatchGenerator generator, AutoFixProperties props) {
        this.llm = llm;
        this.generator = generator;
        this.props = props;
    }

    /**
     * 这个失败原因值不值得重试。
     *
     * 只认 corrupt patch。其余三类失败重试没有意义:
     * - "LLM 未产出 patch 字段" / "不含 unified diff 标记" / "解析不出目标文件":
     *   模型根本没产出补丁, 再问一次只是再赌一次;
     * - "上下文不匹配(基线分叉)": 要的是**重新生成**而不是修格式, 修格式救不了。
     */
    public static boolean worthRetrying(String abortReason) {
        return abortReason != null && abortReason.contains("corrupt patch");
    }

    /**
     * 尝试修格式并重新校验。
     *
     * @param rawPatch    原始 patch 文本(未 strip; 交给 generate 统一处理, 保证口径一致)
     * @param abortReason generator.lastAbortReason() 的原值。**调用方必须先存下来再调本方法**:
     *                    本方法内部会重跑 generate, 而 lastAbortReason 是共享可变字段, 会被覆盖
     * @return 修好且通过 git apply --check 的补丁; 放弃/修不好/开关关闭时 empty
     */
    public Optional<PatchGenerator.GeneratedPatch> tryFix(Path repoPath, String rawPatch, String abortReason) {
        lastAttemptNote = null;
        int attempts = props.getPatch().getFormatFixAttempts();
        if (attempts <= 0) {
            // 关掉时不留 note: 报告里就不该出现"重试过"的字样, 免得人以为试过了
            return Optional.empty();
        }
        if (!worthRetrying(abortReason)) {
            return Optional.empty();
        }

        String reason = abortReason;
        for (int i = 1; i <= attempts; i++) {
            Optional<String> fixed = llm.fixPatchFormat(rawPatch, reason);
            if (fixed.isEmpty()) {
                lastAttemptNote = "格式修复第 " + i + " 次: LLM 放弃或调用失败(原始报错: " + reason + ")";
                log.info("补丁格式修复放弃(第 {} 次): {}", i, reason);
                return Optional.empty();
            }
            Optional<PatchGenerator.GeneratedPatch> re = generator.generate(repoPath, fixed.get());
            if (re.isPresent()) {
                lastAttemptNote = "格式修复第 " + i + " 次成功(git apply --check 已通过); 原始报错: " + reason;
                log.info("补丁格式修复成功(第 {} 次), 原始报错: {}", i, reason);
                return re;
            }
            String newReason = generator.lastAbortReason();
            lastAttemptNote = "格式修复第 " + i + " 次仍未通过: " + newReason + " (原始报错: " + reason + ")";
            log.warn("补丁格式修复第 {} 次仍未通过: {}", i, newReason);
            // 新报错已不是 corrupt(例如变成了基线不匹配) → 再修格式也没用, 立即停
            if (!worthRetrying(newReason)) {
                return Optional.empty();
            }
            reason = newReason;
        }
        return Optional.empty();
    }

    /** 最近一次重试的说明; 没重试过则为 null */
    public String lastAttemptNote() {
        return lastAttemptNote;
    }
}
