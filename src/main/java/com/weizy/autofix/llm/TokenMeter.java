package com.weizy.autofix.llm;

import lombok.extern.slf4j.Slf4j;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 任务级 token 累加器(ThreadLocal)。
 *
 * 为什么 ThreadLocal 在这里是安全的: 全链路串行——@Scheduled(fixedDelay) 单线程 +
 * AutoFixPipeline 的 running 单飞闸门 + processOne 串行 for 循环; 回放侧 PatchReplayService
 * 同样是单飞(并发直接返回 BUSY)。同一线程内一次只有一个任务在跑, 而 @Scheduled 线程与
 * HTTP 请求线程(/run/now、/admin/{afNo}/patch-replay)天然隔离, 不会互相污染。
 * 若将来把 processOne 改成并行流, 这个类必须同步改造(累加器要跟着任务走而不是跟着线程走)。
 *
 * 两条硬约束(都是踩过才知道的形态):
 * 1. end() **必须**放 finally。Spring 的调度线程是复用的, 漏清理会让下一个任务继承上一个
 *    的计数, 表现为"第一条工单 token 特别高、后面越来越离谱"——日志上看不出任何异常,
 *    只会据此得出错误的成本结论。begin() 对残留任务做强制结算 + WARN 作为第二道兜底。
 * 2. 零调用静默。豁免/退避/观察态三条早退路径根本不调 LLM(processOne 注释原文:
 *    "命中就不建上下文、不调 LLM"), 若照样结算, 首夜那种一轮 155 事件、94% 被豁免的场景
 *    会被一百多行 "0 tokens" 刷满, 真正花钱的几条反而被淹掉。
 */
@Slf4j
public final class TokenMeter {

    private static final ThreadLocal<Task> CURRENT = new ThreadLocal<>();

    private TokenMeter() {
    }

    /**
     * 任务边界开启计量。
     *
     * @param taskKey 工单号或指纹。AutoFixPipeline 里 afNo 是在豁免/退避判定之后才生成的,
     *                begin 时只有指纹, 拿到工单号后用 {@link #rename(String)} 补写
     */
    public static void begin(String taskKey) {
        Task stale = CURRENT.get();
        if (stale != null) {
            // 上一个任务漏了 finally 清理(边界放错, 或异常路径绕过了 end)。
            // 强制结算而不是静默覆盖: 覆盖会让这笔消耗凭空消失, 而漏清理本身是必须暴露的 bug
            log.warn("TokenMeter 发现未结算的任务 [{}](调用 {} 次), 任务边界缺 finally; 先行结算",
                    stale.taskKey, stale.calls);
            settle(stale);
        }
        CURRENT.set(new Task(taskKey));
    }

    /** 任务标识补写(见 {@link #begin(String)}); 未开启计量时是空操作 */
    public static void rename(String taskKey) {
        Task t = CURRENT.get();
        if (t != null && taskKey != null && !taskKey.isBlank()) {
            t.taskKey = taskKey;
        }
    }

    /**
     * 记一次调用, 由 {@link LlmClient} 在每次 chat 返回后调用。
     * 未 begin(如 /test/llm 直连 ping)时静默跳过累计, 调用级明细日志不受影响。
     */
    public static void record(LlmStage stage, TokenUsage usage, long elapsedMs) {
        Task t = CURRENT.get();
        if (t == null || usage == null || stage == null) {
            return;
        }
        t.calls++;
        t.elapsedMs += Math.max(0, elapsedMs);
        if (usage.present()) {
            t.prompt += usage.promptTokens();
            t.completion += usage.completionTokens();
            t.total += usage.totalTokens();
        } else {
            t.missingUsage++;
        }
        // [0]=次数 [1]=输入 [2]=输出 [3]=合计
        long[] a = t.byStage.computeIfAbsent(stage, k -> new long[4]);
        a[0]++;
        a[1] += usage.promptTokens();
        a[2] += usage.completionTokens();
        a[3] += usage.totalTokens();
    }

    /**
     * 结算并清理 ThreadLocal。零调用返回 null 且不打日志(类注释约束 2)。
     * 无论有无消耗都会 remove——这正是调用方必须把它放 finally 的理由。
     */
    public static Summary end() {
        Task t = CURRENT.get();
        CURRENT.remove();
        if (t == null || t.calls == 0) {
            return null;
        }
        return settle(t);
    }

    /** 当前是否正在计量(测试与自检用) */
    public static boolean isActive() {
        return CURRENT.get() != null;
    }

    private static Summary settle(Task t) {
        Summary s = new Summary(t.taskKey, t.calls, t.prompt, t.completion, t.total,
                t.elapsedMs, t.missingUsage, stageDetail(t.byStage));
        log.info("[{}] LLM 任务消耗: {} 次调用 · 输入 {} tokens · 输出 {} tokens · 合计 {} tokens"
                        + " · LLM 净耗时 {}ms · 分阶段[{}]{}",
                s.taskKey(), s.calls(), s.promptTokens(), s.completionTokens(), s.totalTokens(),
                s.llmElapsedMs(), s.stageDetail(),
                s.missingUsage() > 0
                        ? " · 注意: " + s.missingUsage() + " 次响应无 usage 字段, 上述数字偏低"
                        : "");
        return s;
    }

    /** 按 enum 声明顺序输出(EnumMap 天然按 ordinal 排序), 诊断→审查→修订与链路时序一致 */
    private static String stageDetail(Map<LlmStage, long[]> byStage) {
        if (byStage.isEmpty()) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        byStage.forEach((stage, a) -> {
            if (sb.length() > 0) {
                sb.append(" · ");
            }
            sb.append(stage.label()).append(' ').append(a[0]).append("次")
                    .append("(in ").append(a[1]).append("/out ").append(a[2]).append(')');
        });
        return sb.toString();
    }

    private static final class Task {
        private String taskKey;
        private int calls;
        private long prompt;
        private long completion;
        private long total;
        private long elapsedMs;
        private int missingUsage;
        private final Map<LlmStage, long[]> byStage = new EnumMap<>(LlmStage.class);

        private Task(String taskKey) {
            this.taskKey = taskKey;
        }
    }

    /**
     * 一个任务的消耗汇总。
     *
     * @param llmElapsedMs LLM 净耗时, **不等于任务总耗时**(任务里还有 mvn 编译/单测、git worktree、
     *                     SLS 拉取)。两者的差值正是"钱花在模型上还是花在构建上"的判据——
     *                     T3 报告第六章称"前三类的耗时几乎全是 LLM 诊断本身", 有了这个字段才能验证
     * @param missingUsage 响应缺 usage 的调用次数; >0 说明 token 数字偏低, 不可直接用于成本决策
     * @param stageDetail  分阶段明细, 形如 {@code 诊断 1次(in 12000/out 800) · 审查 2次(...)}
     */
    public record Summary(String taskKey, int calls, long promptTokens, long completionTokens,
                          long totalTokens, long llmElapsedMs, int missingUsage, String stageDetail) {
    }

    /**
     * 多个任务的轮级汇总(供 AutoFixPipeline.runOnce 汇总整轮消耗)。
     *
     * 做成显式的累加器而不是在调用方摆六七个 long: 任务级 Summary 已经算好了分项,
     * 轮级只是把它们加起来, 让调用方自己维护累加变量等于把同一件事写两遍。
     * 不共享 Summary 类型是因为 taskKey/stageDetail 在轮级无意义(一轮里多个工单),
     * 强行合并会造出口径不清的字段。
     */
    public static final class Tally {
        private int tasks;
        private int calls;
        private int missingUsage;
        private long prompt;
        private long completion;
        private long total;
        private long llmElapsedMs;

        /** 累加一个任务的结算结果; null(零调用静默)直接忽略 */
        public void add(Summary s) {
            if (s == null) {
                return;
            }
            tasks++;
            calls += s.calls();
            missingUsage += s.missingUsage();
            prompt += s.promptTokens();
            completion += s.completionTokens();
            total += s.totalTokens();
            llmElapsedMs += s.llmElapsedMs();
        }

        public boolean isEmpty() {
            return calls == 0;
        }

        public int tasks() {
            return tasks;
        }

        public long totalTokens() {
            return total;
        }

        /** 一行汇总文本, 与任务级日志同口径便于 grep */
        public String describe() {
            return tasks + " 个任务 " + calls + " 次调用 · 输入 " + prompt + " tokens · 输出 "
                    + completion + " tokens · 合计 " + total + " tokens · LLM 净耗时 " + llmElapsedMs + "ms"
                    + (missingUsage > 0
                    ? " · 注意: " + missingUsage + " 次响应无 usage 字段, 上述数字偏低"
                    : "");
        }

        /** 进 /run/now 与日报摘要; 不翻日志也能看到本轮花了多少 */
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tasks", tasks);
            m.put("calls", calls);
            m.put("promptTokens", prompt);
            m.put("completionTokens", completion);
            m.put("totalTokens", total);
            m.put("llmElapsedMs", llmElapsedMs);
            if (missingUsage > 0) {
                m.put("missingUsage", missingUsage);
            }
            return m;
        }
    }
}
