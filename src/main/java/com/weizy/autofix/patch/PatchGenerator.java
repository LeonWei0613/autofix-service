package com.weizy.autofix.patch;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.gitops.GitCommand;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 补丁生成与预校验(V2.2): LLM 的 patch 文本 -> 可应用的补丁对象。
 *
 * 失败即 ABORTED, **不重试拼装**——LLM 被要求"再生成一遍能过的"会硬凑格式,
 * 产出的补丁看似合法实则与问题无关。宁可终止转人工, 不可让硬凑的补丁进分支。
 *
 * 校验顺序(便宜在前): 文本非空 -> 剥代码围栏 -> diff 标记存在 ->
 * 解析文件清单/行数(供分级判定) -> git apply --check(在主仓库只读预演, 不落任何改动)。
 */
@Slf4j
@Component
public class PatchGenerator {

    private final AutoFixProperties props;

    public PatchGenerator(AutoFixProperties props) {
        this.props = props;
    }

    /**
     * 校验通过的补丁。files/plusLines 是分级判定(半径)的输入——分级对象是 diff 性质,
     * 必须在决定"进不进补丁流程"前就有这两个数。
     */
    public record GeneratedPatch(String text, List<String> files, int plusLines) {

        /** 分级/报告用的一句话半径摘要 */
        public String radius() {
            return files.size() + " 文件, +" + plusLines + " 行";
        }
    }

    /** @return 校验失败原因(报告与台账 note 用); 成功时为 null */
    public Optional<GeneratedPatch> generate(Path repoPath, String rawPatch) {
        if (rawPatch == null || rawPatch.isBlank()) {
            return failure("LLM 未产出 patch 字段");
        }
        String text = stripCodeFence(rawPatch);
        if (!looksLikeDiff(text)) {
            return failure("patch 文本不含 unified diff 标记(--- / +++ / diff --git), 疑似代码片段而非补丁");
        }
        List<String> files = parseFiles(text);
        if (files.isEmpty()) {
            return failure("补丁解析不出任何目标文件(缺少 +++ b/... 行)");
        }
        int plus = countPlusLines(text);
        // --check 在主仓库只读预演: 不写工作区、不动索引, 只回答"这个补丁在这棵树上能否干净应用"
        boolean ignoreWs = props.getPatch().isApplyIgnoreWhitespace();
        GitCommand.Out out = GitCommand.runStdin(repoPath, text, props.getPatch().getGitTimeoutSeconds(),
                applyArgs(true, ignoreWs));
        if (!out.ok()) {
            return failure("git apply --check 预校验失败: " + firstLines(out.tail(), 5)
                    + applyHint(out.tail(), ignoreWs));
        }
        return Optional.of(new GeneratedPatch(text, files, plus));
    }

    /**
     * git apply 的参数。预校验(本类)与实际应用(PatchApplier)**必须共用这一份**:
     * 两边容错口径一旦漂移, 就会出现"预校验放行但应用失败"(白建一次 worktree、白跑一次分级),
     * 或者反过来"预校验拦掉了本可应用的补丁"(白白 ABORTED, 且报告把原因写成基线分叉误导人)。
     * PatchApplier 类注释里"应用失败是异常路径(预校验同树必然通过)"这个前提, 就是靠这里成立的。
     *
     * @param check            true = 只预演不落盘(--check); false = 真正应用
     * @param ignoreWhitespace true = 忽略上下文行的空白差异(--ignore-whitespace)
     */
    public static String[] applyArgs(boolean check, boolean ignoreWhitespace) {
        List<String> args = new ArrayList<>(4);
        args.add("apply");
        if (ignoreWhitespace) {
            args.add("--ignore-whitespace");
        }
        if (check) {
            args.add("--check");
        }
        // 补丁从 stdin 读: 落临时文件会把未入库的补丁内容写进磁盘, 还多一处清理责任
        args.add("-");
        return args.toArray(String[]::new);
    }

    /**
     * git apply 失败时给人看的归因提示。**三类失败必须分开说**, 混为一谈就是把人往错方向引
     * (与编译门"环境故障被写成 LLM 拒绝修订"是同一个病):
     * ① corrupt patch = 补丁**自身结构**损坏, 与仓库基线无关——多为 @@ 头声明的行数与块内实际
     *    行数不符(2026-11-06 AF-20261106-425 hunk2 声明新侧 7 行、实际 6 行);
     * ② 已开空白容错仍 does not apply = 不是缩进问题, 剩下两个已取证的候选: 上下文文字与基线
     *    对不上, 或某个 @@ 块以 '+' 行结尾(块尾缺上下文行, git 严格模式一律拒);
     * ③ 未开容错 = 空白差异仍在候选里, 按基线分叉处理。
     *
     * ② 里把"块尾缺上下文"列出来是实测结果: AF-425 两个 hunk 都以 '+' 行结尾, 补上 3 行尾随
     * 上下文后**严格模式直接通过**; 而只加 --recount 仍失败。没有这一句, 报告会把人引去查基线。
     */
    static String applyHint(String gitOutput, boolean ignoreWhitespace) {
        String s = gitOutput == null ? "" : gitOutput;
        if (s.contains("corrupt patch")) {
            return " (补丁自身结构损坏, 与仓库基线无关: 多为 @@ 头声明的行数与块内实际行数不符,"
                    + " 也可能是缺行首 ' '/'-'/'+' 标记或末尾缺换行; 该逐行数 diff 本身, 不必去查基线)";
        }
        if (ignoreWhitespace) {
            return " (已忽略上下文空白差异仍不匹配, 非缩进问题: 要么上下文文字与基线对不上,"
                    + " 要么某个 @@ 块以 '+' 行结尾——块尾缺上下文行 git 会整条拒绝)";
        }
        return " (上下文不匹配=补丁基线与 origin/master 已分叉)";
    }

    private Optional<GeneratedPatch> failure(String reason) {
        // ABORTED 的原因要进报告: 排查"为什么这条没出补丁"不应依赖翻服务日志
        log.warn("补丁生成终止(ABORTED): {}", reason);
        lastAbortReason = reason;
        return Optional.empty();
    }

    /** 最近一次失败原因(线程局部不搞了: 单机单流水线, 并发补丁链路本身被 maxPerRun 限到个位数) */
    private volatile String lastAbortReason;

    public String lastAbortReason() {
        return lastAbortReason;
    }

    /** LLM 输出常带 ```diff 围栏, 逐行剥掉首尾围栏行(中间的围栏属于代码内容, 不动) */
    public static String stripCodeFence(String raw) {
        String[] lines = raw.strip().split("\n", -1);
        int start = 0;
        int end = lines.length;
        if (lines.length > 0 && lines[start].strip().startsWith("```")) {
            start++;
        }
        if (end > start && lines[end - 1].strip().startsWith("```")) {
            end--;
        }
        String out = String.join("\n", java.util.Arrays.copyOfRange(lines, start, end)).strip();
        // 尾换行是 unified diff 的一部分: git apply 对最后一行不以 \n 结束的补丁直接报
        // corrupt patch(实测)。剥围栏和 strip() 都会带走尾 \n, 这里统一补回。
        // ReviewPipeline 的修订路径同样经过本方法, 修订补丁因此一并修复。
        return out.isEmpty() ? out : out + "\n";
    }

    public static boolean looksLikeDiff(String text) {
        return text.contains("diff --git ") || (text.contains("\n+++ ") || text.startsWith("+++ "))
                && (text.contains("\n--- ") || text.startsWith("--- "));
    }

    public static List<String> parseFiles(String text) {
        List<String> files = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (line.startsWith("+++ b/")) {
                String f = line.substring(6).trim();
                // 截掉 git diff 尾部时间戳: 真实 git diff 用 TAB 分隔
                // (+++ b/Foo.java\t2026-10-29 ...), 手写/LLM 输出常是空格; 取最先出现者
                int tab = f.indexOf('\t');
                int sp = f.indexOf(' ');
                int cut = tab < 0 ? sp : (sp >= 0 && sp < tab ? sp : tab);
                if (cut > 0) {
                    f = f.substring(0, cut);
                }
                if (!f.isBlank()) {
                    files.add(f);
                }
            }
        }
        return files;
    }

    /** + 行数(变更半径的量化; 不算 +++ 头行) */
    public static int countPlusLines(String text) {
        int n = 0;
        for (String line : text.split("\n", -1)) {
            if (line.startsWith("+") && !line.startsWith("+++")) {
                n++;
            }
        }
        return n;
    }

    public static String firstLines(String s, int max) {
        String[] lines = s.strip().split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(max, lines.length); i++) {
            if (sb.length() > 0) {
                sb.append(" | ");
            }
            sb.append(lines[i].strip());
        }
        return sb.length() == 0 ? "(无输出)" : sb.toString();
    }
}
