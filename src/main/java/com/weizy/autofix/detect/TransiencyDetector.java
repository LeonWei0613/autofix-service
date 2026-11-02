package com.weizy.autofix.detect;

import com.weizy.autofix.config.AutoFixProperties;
import com.weizy.autofix.ledger.FixRecordStore;
import com.weizy.autofix.signal.FingerprintAggregator;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 发版窗口瞬时错误三信号判定(延迟确认机制, 方案见 docs/【需求】发版窗口瞬时错误延迟确认机制.md)。
 *
 * 实证来源(2026-10-29 干跑首夜, 生产): 4 条发版/重启窗口噪声各消耗一次 LLM 诊断并推卡片;
 * 反例 AF-20261022-732 同类型异常持续 226 分钟, 是真故障。
 * 由此得出分水岭: <b>短命聚集 vs 持续复现</b>, 而非异常类型本身 ——
 * 所以这里只判"疑似"(交给观察窗复查), 不做类型豁免(那是 ExemptionStore 的职责, 会永久屏蔽)。
 *
 * 三信号:
 * <pre>
 *   A 异常类型   连接/加载/超时类全限定名前缀      硬条件(不命中直接不疑似)
 *   B 时间聚集   事件 span < spanMinutes          硬条件(发版是分钟级事件)
 *   C 框架层位置 ClientProxy 等连接/服务框架帧    软条件(只提置信, 不参与裁决)
 * </pre>
 */
@Component
public class TransiencyDetector {

    /**
     * 连接/加载/超时类异常(信号 A, 前缀匹配覆盖子类)。
     * 初版清单, 按干跑周数据校准扩充; 方案文档明确: 类型不是分水岭, span 才是,
     * 清单偏宽的代价只是多进一轮观察(升级路径兜底), 不会吞真故障。
     */
    static final List<String> CONNECTIVE_EXCEPTIONS = List.of(
            "org.apache.thrift.transport.TTransportException",   // Thrift 连接被对端关闭(首夜 -569/-570/-574)
            "java.util.ServiceConfigurationError",               // 服务未就绪找不到配置(首夜 -571)
            "java.net.ConnectException",
            "java.net.SocketTimeoutException",
            "java.util.concurrent.TimeoutException",
            "org.springframework.dao.QueryTimeoutException",
            "java.io.IOException"                                // 连接被对端关闭类(含子类)
    );

    /**
     * 框架层位置(信号 C, contains 匹配): RPC 客户端代理 / Thrift 非阻塞服务端等连接层栈帧。
     * 命中只提置信(报告与日志标注), 不参与裁决 —— 业务代码位置的连接异常同样可能是发版噪声。
     */
    static final List<String> FRAMEWORK_LOCATIONS = List.of(
            "ClientProxy",
            "AbstractNonblockingServer"
    );

    private final AutoFixProperties props;

    public TransiencyDetector(AutoFixProperties props) {
        this.props = props;
    }

    /** 机制是否启用(总开关, false 时判定恒不疑似, 完全恢复现状链路) */
    public boolean enabled() {
        return props.getTransiency().isEnabled();
    }

    /**
     * 判定一条聚合错误是否疑似发版瞬时。
     * 信号 A、B 都命中才疑似; 信号 C 只影响置信标注。
     */
    public Verdict verdict(FingerprintAggregator.AggregatedError agg) {
        if (!enabled()) {
            return Verdict.NOT_SUSPECTED;
        }
        String exception = agg.getLast().getExceptionType();
        boolean typeHit = exception != null
                && CONNECTIVE_EXCEPTIONS.stream().anyMatch(exception::startsWith);
        if (!typeHit) {
            return Verdict.NOT_SUSPECTED;
        }
        // span = 首末事件差(时间戳是 epoch 秒, ÷60 得分钟): 拉取窗口内持续复现的问题
        // span 会顶到窗口宽度, 发版噪声是分钟级。
        // (用 ÷60000 会把 10 分钟算成 0 分钟 —— 毫秒/秒单位假设错误, 长故障会被当成短命噪声)
        long spanMinutes = (agg.getLastSeen() - agg.getFirstSeen()) / 60L;
        if (spanMinutes >= props.getTransiency().getSpanMinutes()) {
            return Verdict.NOT_SUSPECTED;
        }
        String location = agg.getLast().location();
        boolean framework = location != null
                && FRAMEWORK_LOCATIONS.stream().anyMatch(location::contains);
        return new Verdict(true, framework);
    }

    /**
     * 观察行到期复查时, 判定观察期内是否再现过。
     *
     * 原理: 进观察态时 last_seen = 事件时间(早于插入时刻), created_at = 插入时刻,
     * 所以初始恒有 last_seen &lt; created_at; 观察期内的再现会经 bump() 把 last_seen
     * 推到插入时刻之后。用时间大小关系携带"是否再现"这一比特, 不需要额外列。
     */
    public boolean recurredDuringObservation(FixRecordStore.FixRecord rec) {
        return rec.lastSeen() > rec.createdAt();
    }

    /**
     * @param suspected    是否疑似(A+B 硬条件均命中)
     * @param frameworkHit 信号 C 是否命中(只影响置信标注, 不影响裁决)
     */
    public record Verdict(boolean suspected, boolean frameworkHit) {

        static final Verdict NOT_SUSPECTED = new Verdict(false, false);

        /** 置信标注: 三个信号全命中为高, 仅硬条件为中(供卡片/日志区分, 不改变处理路径) */
        public String confidence() {
            return frameworkHit ? "高" : "中";
        }
    }
}
