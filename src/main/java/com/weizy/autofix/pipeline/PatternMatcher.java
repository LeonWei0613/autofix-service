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
        String key = agg.getLast().getExceptionType() + "#" + anchor;
        Optional<Pattern> hit = library.byKey(key);
        hit.ifPresent(library::recordHit);
        return hit;
    }
}
