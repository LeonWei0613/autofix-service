package com.weizy.autofix.ledger;

import java.util.Locale;

/**
 * 问题解决状态机。
 *
 * 为什么不能只有 PUSHED/LOCAL_ONLY: 那两个是**投递状态**(卡片发出去没有),
 * 不回答"解决了没有"。缺了这一层, 群里的卡片就是只进不出的死消息,
 * 而"每 24h 重推一次未修问题"也无法收敛。
 *
 * 转移:
 * <pre>
 *   (新问题) ──推送──> OPEN ──人工──> FIXING ──人工──> RESOLVED
 *                       │                                 │
 *                       ├──连续 silenceHours 未复现──> SILENT ──满 autoResolveDays──> RESOLVED
 *                       │                              │
 *                       │                              └──又复现(说明机器猜错了)──> OPEN
 *                       │
 *                       └──退避到期仍复现──> 重推, 停留 OPEN(push_count++)
 *
 *   RESOLVED / IGNORED / WONTFIX / EXEMPTED ──又复现──> RECURRED(立即重推, 卡片标"复发")
 *
 *   (新疑似瞬时) ──延迟确认──> SILENT[observe=transient] ──观察窗内归零──> TRANSIENT(发版噪声归档)
 *                                     │
 *                                     └──观察期内再現──> OPEN(升级正常链路, 下轮推送)
 *   TRANSIENT 后又出现(再发版) ──> 重新进观察态(不重推: 发版是周期性事件, 每次都短命)
 * </pre>
 */
public enum ResolveStatus {

    /** 已推送, 未解决; 按退避序列提醒 */
    OPEN,
    /** 人工标记处理中; 不提醒(有人在修, 再催是噪声) */
    FIXING,
    /** 自动探测: 连续 silenceHours 未复现; 不提醒, 进"待确认已解决"清单 */
    SILENT,
    /** 已解决(人工确认, 或 SILENT 满期自动转正); 复现视为复发 */
    RESOLVED,
    /** 误报: 工具判错了; 复现视为复发, **计入误报率** */
    IGNORED,
    /** 不修: 业务决定接受风险; 复现视为复发, 不计入误报率 */
    WONTFIX,
    /** 豁免: 确有问题但历史包袱不可动; 复现视为复发, 不计入误报率也不计入治理率分母 */
    EXEMPTED,
    /** 复发: 终态后又复现, 已重推; 按退避序列提醒 */
    RECURRED,
    /**
     * 已归档: 指纹算法变更(锚点去掉行号)之前的旧记录。
     *
     * 为何必须单独一个态而不是沿用 OPEN: 这些行的指纹含行号, 与新算法算出的指纹
     * 永远对不上, 所以既不会被 bump 也不会被改状态 —— 是结构性僵尸。
     * 若以 OPEN 身份留在台账里, 它们会按 first_seen 排在"长期未修"最前面,
     * 把日报名额全占满, 而人对着它们什么也做不了(标状态也没用, 新事件走的是新行)。
     * 不直接删行是为了保留 af_no 与报告文件的对应关系(历史证据不能丢)。
     */
    ARCHIVED,
    /**
     * 发版窗口瞬时错误: 延迟确认机制判定归档(连接/加载/超时类 × 短命聚集, 观察窗内归零)。
     *
     * 与 EXEMPTED 同级不计有效 bug(它不是代码缺陷, 是发版时序), 但不进 terminal:
     * 复现意味着又发了一次版, 正确动作是重新观察(大概率又短命), 而不是按复发立即重推
     * —— 否则每次发版都会为同一位置刷一张"复发"卡片, 延迟确认就白做了。
     * 实际拦截由 AutoFixPipeline 的观察分支负责(疑似命中 + 前状态为 TRANSIENT → 重新观察)。
     */
    TRANSIENT;

    /** 是否允许按退避序列提醒(其余状态一律静默) */
    public boolean remindable() {
        return this == OPEN || this == RECURRED;
    }

    /**
     * 终态: 复现即视为"复发", 转 RECURRED 并立即重推。
     * 这些状态代表人或业务已经下过结论, 结论被推翻必须让人知道。
     */
    public boolean terminal() {
        return this == RESOLVED || this == IGNORED || this == WONTFIX || this == EXEMPTED;
    }

    /**
     * 机器猜测态: 复现只说明"连续 N 小时未出现"这个猜测不成立,
     * 回 OPEN 走正常退避即可, 不算复发(复发意味着推翻人的结论, 语义更重)。
     */
    public boolean guessed() {
        return this == SILENT;
    }

    /**
     * 统计口径: 是否算"有效 bug"。
     * 误报(IGNORED)是工具判错, 豁免(EXEMPTED)是判对了但不可动 —— 两者都不该算进
     * "待修问题数", 否则治理率永远上不去, 且豁免会让误报率失真。
     */
    public boolean countsAsValidBug() {
        return this != IGNORED && this != EXEMPTED && this != ARCHIVED && this != TRANSIENT;
    }

    /** 是否已关闭(不再占用注意力)。ARCHIVED 不是 terminal 但同样不该再被关注 */
    public boolean closed() {
        return terminal() || this == ARCHIVED || this == TRANSIENT;
    }

    /** 容错解析: 空值/未知值一律回落 OPEN, 不因脏数据让整轮统计崩掉 */
    public static ResolveStatus parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return OPEN;
        }
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return OPEN;
        }
    }
}
