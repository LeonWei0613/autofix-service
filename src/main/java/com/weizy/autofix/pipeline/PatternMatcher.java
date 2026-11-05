package com.weizy.autofix.pipeline;

import com.weizy.autofix.ledger.Pattern;
import com.weizy.autofix.ledger.PatternLibrary;
import com.weizy.autofix.signal.FingerprintAggregator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 指纹 -> 模式库匹配。
 *
 * pattern_key 口径与指纹锚点完全一致(异常类型 + 首业务帧 locationKey),
 * 匹配即一次 Map 查询; 无业务帧或未命中走通用诊断路径(不带模式参考)。
 *
 * 位置纪律: 只在豁免/退避放行、代码上下文建好之后调用——它是零成本查询,
 * 但它的产出(模式参考)只有 LLM 消费, 放前面只是白统计。
 */
@Component
@RequiredArgsConstructor
public class PatternMatcher {

    private final PatternLibrary library;

    public Optional<Pattern> match(FingerprintAggregator.AggregatedError agg) {
        if (!library.enabled()) {
            return Optional.empty();
        }
        String anchor = agg.anchorKey();
        if (anchor == null) {
            // 无业务帧的聚合(如纯超时类)锚点不存在, 无法可靠定位到类, 不做模式匹配
            return Optional.empty();
        }
        library.recordLookup();
        Optional<Pattern> hit = byAnchor(agg, anchor);
        hit.ifPresent(library::recordHit);
        return hit;
    }

    /**
     * 只读匹配(T3 补丁回放用): 命中口径与 match() 完全一致, 但**不计 lookups/matches**。
     *
     * 命中率是生产链路的可见性指标(入日报, 也是 V2.3 免审准入的参考):
     * 回放是人为触发的验证, 一次批量回放十几条就能把分母灌大, 让人误判模式库的真实覆盖度。
     */
    public Optional<Pattern> matchReadOnly(FingerprintAggregator.AggregatedError agg) {
        if (!library.enabled()) {
            return Optional.empty();
        }
        String anchor = agg.anchorKey();
        return anchor == null ? Optional.empty() : byAnchor(agg, anchor);
    }

    /** pattern_key 口径: 异常类型#类全名#方法(与指纹锚点同一套 locationKey) */
    private Optional<Pattern> byAnchor(FingerprintAggregator.AggregatedError agg, String anchor) {
        return library.byKey(agg.getLast().getExceptionType() + "#" + anchor);
    }
}
