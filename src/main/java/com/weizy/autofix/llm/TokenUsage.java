package com.weizy.autofix.llm;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 单次 LLM 调用的 token 消耗, 直接取自 OpenAI 兼容协议响应体的 usage 字段。
 *
 * 不自建分词器估算: 协议返回的就是计费口径的真实值, 任何本地估算(按字符数除 4 之类)
 * 都和账单对不上, 反而会误导成本判断。项目当前是非流式调用(BodyHandlers.ofString,
 * 未传 stream), 该形态下 usage 必定随响应返回; 若将来改流式, 需显式带
 * stream_options.include_usage 才有这个字段。
 *
 * @param promptTokens     输入 token(system + user prompt)
 * @param completionTokens 输出 token
 * @param totalTokens      合计; 兼容实现只给分项不给合计时由前两项相加兜底
 * @param present          endpoint 是否真的返回了 usage。**缺失必须与"消耗为 0"区分开**:
 *                         否则网关裁剪或协议变更会让计量静默退化成永远 0, 而日志上一切正常,
 *                         等到拿它做成本决策时才发现全是假的
 */
public record TokenUsage(long promptTokens, long completionTokens, long totalTokens, boolean present) {

    /** usage 缺失: 三项全 0 但 present=false */
    public static final TokenUsage MISSING = new TokenUsage(0, 0, 0, false);

    public static TokenUsage from(JsonNode root) {
        JsonNode u = root == null ? null : root.path("usage");
        if (u == null || u.isMissingNode() || u.isNull()) {
            return MISSING;
        }
        long in = u.path("prompt_tokens").asLong(0);
        long out = u.path("completion_tokens").asLong(0);
        long total = u.path("total_tokens").asLong(0);
        if (total <= 0) {
            total = in + out;
        }
        return new TokenUsage(in, out, total, true);
    }
}
